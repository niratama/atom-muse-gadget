package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

fun main() {
    // fitWithin: cap long edge, keep aspect, never upscale.
    check("fit landscape",
        CameraPhoto.fitWithin(4032, 3024, 1600).toList() == listOf(1600, 1200))
    check("fit portrait",
        CameraPhoto.fitWithin(3024, 4032, 1600).toList() == listOf(1200, 1600))
    check("fit already small",
        CameraPhoto.fitWithin(800, 600, 1600).toList() == listOf(800, 600))
    check("fit degenerate",
        CameraPhoto.fitWithin(0, 0, 1600).toList() == listOf(1, 1))

    // sampleSize: power of two, long edge stays >= cap when possible.
    check("sample big", CameraPhoto.sampleSize(4032, 3024, 1600) == 2)
    check("sample huge", CameraPhoto.sampleSize(8000, 6000, 1600) == 4)
    check("sample small", CameraPhoto.sampleSize(1280, 720, 1600) == 1)

    // Preview choice on the 240x432 screen: 16:9-ish covering
    // size, smallest first.
    val previewSizes = listOf(
        intArrayOf(1920, 1080), intArrayOf(1280, 720),
        intArrayOf(640, 480), intArrayOf(320, 240)
    )
    check("preview picks 720p",
        CameraPhoto.choosePreviewSize(previewSizes, 240, 432)
            ?.toList() == listOf(1280, 720))
    check("preview empty",
        CameraPhoto.choosePreviewSize(emptyList(), 240, 432) == null)
    check("preview fallback largest",
        CameraPhoto.choosePreviewSize(
            listOf(intArrayOf(640, 480), intArrayOf(320, 240)), 240, 432
        )?.toList() == listOf(640, 480))

    // Capture choice: largest within ~16 MP.
    check("capture picks largest within cap",
        CameraPhoto.chooseCaptureSize(
            listOf(
                intArrayOf(5312, 3984), intArrayOf(4032, 3024),
                intArrayOf(1920, 1080)
            )
        )?.toList() == listOf(4032, 3024))
    check("capture all above cap picks smallest",
        CameraPhoto.chooseCaptureSize(
            listOf(intArrayOf(8000, 6000), intArrayOf(6000, 4500))
        )?.toList() == listOf(6000, 4500))
    check("capture empty",
        CameraPhoto.chooseCaptureSize(emptyList()) == null)

    // Rotation: back sensor 90 portrait -> 90; front adds.
    check("rotation back portrait",
        CameraPhoto.rotationDegrees(90, 0, false) == 90)
    check("rotation back landscape",
        CameraPhoto.rotationDegrees(90, 90, false) == 0)
    check("rotation front portrait",
        CameraPhoto.rotationDegrees(270, 0, true) == 270)
    check("rotation wraps",
        CameraPhoto.rotationDegrees(90, 270, false) == 180)
    // Sideways stills (0.15.3): back top-left needs no pixel
    // rotation, top-right needs 180; front adds display.
    check("rotation back top-left",
        CameraPhoto.rotationDegrees(90, 90, false) == 0)
    check("rotation back top-right",
        CameraPhoto.rotationDegrees(90, 270, false) == 180)
    check("rotation front top-left",
        CameraPhoto.rotationDegrees(270, 90, true) == 0)
    check("rotation front top-right",
        CameraPhoto.rotationDegrees(270, 270, true) == 180)

    // Physical orientation -> display degrees (0.15.3).
    // Listener: 0 portrait, 90 top pointing right, 180
    // upside down, 270 top pointing left; display rotation
    // runs the other way. Unknown keeps the last value.
    check("display portrait",
        CameraPhoto.displayDegreesFromOrientation(0) == 0)
    check("display top-right",
        CameraPhoto.displayDegreesFromOrientation(90) == 270)
    check("display upside down",
        CameraPhoto.displayDegreesFromOrientation(180) == 180)
    check("display top-left",
        CameraPhoto.displayDegreesFromOrientation(270) == 90)
    check("display rounds near portrait",
        CameraPhoto.displayDegreesFromOrientation(350) == 0 &&
            CameraPhoto.displayDegreesFromOrientation(44) == 0)
    check("display rounds near top-left",
        CameraPhoto.displayDegreesFromOrientation(260) == 90 &&
            CameraPhoto.displayDegreesFromOrientation(314) == 90)
    check("display unknown",
        CameraPhoto.displayDegreesFromOrientation(-1) == null)
    check("display out of range",
        CameraPhoto.displayDegreesFromOrientation(360) == null)

    // Video hint (0.15.3, record 83 #22): same sign rule
    // as stills — back sensor - display, front sensor +
    // display. Back sensor 90: portrait 90 (device
    // evidence: upright), top-left 0 (was rotated right 90
    // with hint 90), top-right 180, upside down 270.
    // Front sensor 270 sideways was 180 off before #22
    // (top-left 180 / top-right 0); portrait and upside
    // down coincidentally matched.
    check("hint back portrait",
        CameraPhoto.videoOrientationHint(90, 0, false) == 90)
    check("hint back top-left",
        CameraPhoto.videoOrientationHint(90, 90, false) == 0)
    check("hint back top-right",
        CameraPhoto.videoOrientationHint(90, 270, false) == 180)
    check("hint back upside down",
        CameraPhoto.videoOrientationHint(90, 180, false) == 270)
    check("hint front portrait",
        CameraPhoto.videoOrientationHint(270, 0, true) == 270)
    check("hint front top-left",
        CameraPhoto.videoOrientationHint(270, 90, true) == 0)
    check("hint front top-right",
        CameraPhoto.videoOrientationHint(270, 270, true) == 180)
    check("hint front upside down",
        CameraPhoto.videoOrientationHint(270, 180, true) == 90)
    check("hint matches still rotation",
        listOf(0, 90, 180, 270).all { d ->
            CameraPhoto.videoOrientationHint(270, d, true) ==
                CameraPhoto.rotationDegrees(270, d, true) &&
                CameraPhoto.videoOrientationHint(90, d, false) ==
                    CameraPhoto.rotationDegrees(90, d, false)
        })

    // Initial display degrees from Surface.ROTATION_*
    // (record 83 #11): reverse portrait seeds 180.
    check("surface rotation degrees",
        CameraPhoto.displayDegreesFromSurfaceRotation(0) == 0 &&
            CameraPhoto.displayDegreesFromSurfaceRotation(1) == 90 &&
            CameraPhoto.displayDegreesFromSurfaceRotation(2) == 180 &&
            CameraPhoto.displayDegreesFromSurfaceRotation(3) == 270)
    // Preview transform: only reverse portrait rotates.
    check("preview rotation reverse portrait",
        CameraPhoto.previewRotationDegrees(180) == 180)
    check("preview rotation portrait/sideways identity",
        CameraPhoto.previewRotationDegrees(0) == 0 &&
            CameraPhoto.previewRotationDegrees(90) == 0 &&
            CameraPhoto.previewRotationDegrees(270) == 0)

    // Compress attempts: quality ladder first, then shrink,
    // terminates at the floor.
    val attempts = CameraPhoto.compressAttempts()
    check("attempts start at cap/q85",
        attempts.first() == (1600 to 85))
    check("attempts ladder before shrink",
        attempts[4] == (1600 to 45) && attempts[5].first == 1200)
    check("attempts end at floor",
        attempts.last().first == CameraPhoto.MIN_DIMENSION)
    check("attempts caps non-increasing",
        attempts.zipWithNext().all { (a, b) -> b.first <= a.first })

    // Photo payload: image-only by default (0.15.1, Charm
    // style; message "" like the voice note). A non-blank
    // message restores the 0.15.0 text item (fallback).
    val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
    val json = PhotoMessage.payloadJson("gadget-test", jpeg)
    val parsed = MiniJson.parseObject(json)
    check("photo message empty", parsed["message"] == "")
    check("photo device id", parsed["device_id"] == "gadget-test")
    check("photo output modality", parsed["output_modality"] == "text")
    check("photo no session by default", !parsed.containsKey("session_id"))
    @Suppress("UNCHECKED_CAST")
    val items = parsed["items"] as List<Map<String, Any?>>
    check("photo one item", items.size == 1)
    check("photo image item",
        items[0]["type"] == "image" &&
            items[0]["mime_type"] == "image/jpeg" &&
            items[0]["filename"] == "photo.jpg")
    check("photo base64 round-trip",
        java.util.Base64.getDecoder()
            .decode(items[0]["data_base64"] as String)
            .contentEquals(jpeg))

    val sideJson = PhotoMessage.payloadJson(
        "gadget-test", jpeg, sessionId = "abc-123"
    )
    val side = MiniJson.parseObject(sideJson)
    check("photo session id", side["session_id"] == "abc-123")
    @Suppress("UNCHECKED_CAST")
    val sideItems = side["items"] as List<Map<String, Any?>>
    check("photo side chat image only",
        sideItems.size == 1 && sideItems[0]["type"] == "image")

    // Fallback shape: explicit message -> text item first.
    val fb = MiniJson.parseObject(
        PhotoMessage.payloadJson(
            "gadget-test", jpeg,
            message = "写真を撮りました。見てください。"
        )
    )
    @Suppress("UNCHECKED_CAST")
    val fbItems = fb["items"] as List<Map<String, Any?>>
    check("photo fallback text item",
        fb["message"] == "写真を撮りました。見てください。" &&
            fbItems.size == 2 && fbItems[0]["type"] == "text" &&
            fbItems[1]["type"] == "image")

    check("photo rejects empty", try {
        PhotoMessage.payloadJson("gadget-test", ByteArray(0)); false
    } catch (e: IllegalArgumentException) { true })
    check("photo rejects over 2MiB", try {
        PhotoMessage.payloadJson(
            "gadget-test", ByteArray(CameraPhoto.MAX_IMAGE_BYTES + 1)
        ); false
    } catch (e: IllegalArgumentException) { true })

    // Video size: largest within 640 long edge, sane aspect.
    check("video picks 640x480",
        CameraPhoto.chooseVideoSize(
            listOf(
                intArrayOf(1920, 1080), intArrayOf(1280, 720),
                intArrayOf(640, 480), intArrayOf(320, 240)
            )
        )?.toList() == listOf(640, 480))
    check("video prefers 16:9 within cap",
        CameraPhoto.chooseVideoSize(
            listOf(intArrayOf(640, 360), intArrayOf(640, 480))
        )?.toList() == listOf(640, 480))
    check("video all above cap picks smallest",
        CameraPhoto.chooseVideoSize(
            listOf(intArrayOf(1920, 1080), intArrayOf(1280, 720))
        )?.toList() == listOf(1280, 720))
    check("video empty",
        CameraPhoto.chooseVideoSize(emptyList()) == null)

    // Bitrate fits the target over the cap, clamped.
    check("bitrate 10s in budget",
        CameraPhoto.videoBitrate(10_000) in 400_000..1_200_000 &&
            CameraPhoto.videoBitrate(10_000).toLong() * 10 / 8 <=
                CameraPhoto.TARGET_VIDEO_BYTES)
    check("bitrate clamps high",
        CameraPhoto.videoBitrate(1_000) == 1_200_000)
    check("bitrate clamps low",
        CameraPhoto.videoBitrate(120_000) == 400_000)
    check("bitrate degenerate",
        CameraPhoto.videoBitrate(0) == 1_000_000)

    // Video payload: file item, video/mp4, no text (0.15.2).
    val mp4 = byteArrayOf(0, 0, 0, 24, 0x66, 0x74, 0x79, 0x70)
    val vParsed = MiniJson.parseObject(
        VideoMessage.payloadJson("gadget-test", mp4, sessionId = "abc-123")
    )
    check("video message empty", vParsed["message"] == "")
    check("video session id", vParsed["session_id"] == "abc-123")
    @Suppress("UNCHECKED_CAST")
    val vItems = vParsed["items"] as List<Map<String, Any?>>
    check("video one item", vItems.size == 1)
    check("video file item",
        vItems[0]["type"] == "file" &&
            vItems[0]["mime_type"] == "video/mp4" &&
            vItems[0]["filename"] == "video.mp4")
    check("video base64 round-trip",
        java.util.Base64.getDecoder()
            .decode(vItems[0]["data_base64"] as String)
            .contentEquals(mp4))
    check("video rejects empty", try {
        VideoMessage.payloadJson("gadget-test", ByteArray(0)); false
    } catch (e: IllegalArgumentException) { true })
    check("video rejects over 2MiB", try {
        VideoMessage.payloadJson(
            "gadget-test", ByteArray(CameraPhoto.MAX_VIDEO_BYTES + 1)
        ); false
    } catch (e: IllegalArgumentException) { true })

    println("camera: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}
