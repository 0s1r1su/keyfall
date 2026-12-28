@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
)

package com.keyfall.app.ui

import com.keyfall.app.util.AppLog
import com.keyfall.app.util.PlatformFs
import com.keyfall.app.util.randomUuidShort
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypeAudio
import platform.darwin.NSObject

/**
 * Presents the native iOS Files picker (`UIDocumentPickerViewController`, `asCopy = true`)
 * for importing MP3, M4A, AAC, WAV, FLAC, AIFF, ALAC, and OGG tracks.
 */
object IosDocumentPicker {
    private const val TAG = "IosDocumentPicker"
    private var activeDelegate: NSObject? = null

    fun presentAudioPicker(
        onPicked: (copiedPath: String, displayName: String) -> Unit,
        onCancel: () -> Unit = {},
    ) {
        val presenter = findTopViewController()
        if (presenter == null) {
            AppLog.w(TAG, "Unable to locate active UIViewController to present UIDocumentPicker")
            onCancel()
            return
        }

        val types = listOfNotNull(
            UTTypeAudio,
            UTType.typeWithIdentifier("org.xiph.flac"),
            UTType.typeWithIdentifier("org.xiph.ogg"),
            UTType.typeWithIdentifier("public.mp3"),
            UTType.typeWithIdentifier("public.mpeg-4-audio"),
        )

        val picker = UIDocumentPickerViewController(
            forOpeningContentTypes = types,
            asCopy = true,
        )
        picker.allowsMultipleSelection = false

        val delegate = object : NSObject(), UIDocumentPickerDelegateProtocol {
            override fun documentPicker(
                controller: UIDocumentPickerViewController,
                didPickDocumentsAtURLs: List<*>,
            ) {
                activeDelegate = null
                val url = didPickDocumentsAtURLs.firstOrNull() as? NSURL
                val srcPath = url?.path
                if (srcPath.isNullOrBlank()) {
                    onCancel()
                    return
                }
                val displayName = url.lastPathComponent ?: "track.mp3"
                val stagingPath = "${NSTemporaryDirectory()}kf_import_${randomUuidShort(8)}_$displayName"
                val bytes = PlatformFs.readBytes(srcPath)
                if (bytes != null && bytes.isNotEmpty()) {
                    PlatformFs.writeBytesAtomic(stagingPath, bytes)
                    onPicked(stagingPath, displayName)
                } else {
                    onPicked(srcPath, displayName)
                }
            }

            override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
                activeDelegate = null
                onCancel()
            }
        }
        activeDelegate = delegate
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
    }

    private fun findTopViewController(): UIViewController? {
        val scenes = UIApplication.sharedApplication.connectedScenes
        var root: UIViewController? = null
        for (rawScene in scenes) {
            val windowScene = rawScene as? UIWindowScene ?: continue
            for (rawWin in windowScene.windows) {
                val window = rawWin as? UIWindow ?: continue
                if (window.isKeyWindow()) {
                    root = window.rootViewController
                    break
                }
            }
            if (root != null) break
        }
        if (root == null) {
            @Suppress("DEPRECATION")
            root = UIApplication.sharedApplication.keyWindow?.rootViewController
        }
        var current = root
        while (current?.presentedViewController != null) {
            current = current.presentedViewController
        }
        return current
    }
}
