package com.lumi.camera.ui

import com.lumi.camera.camera.Extent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import com.lumi.camera.vision.PostShotRecrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface GalleryPreview {
    data object Loading : GalleryPreview
    data object Failed : GalleryPreview
    data class Loaded(val bitmap: Bitmap, val exportSize: Extent) : GalleryPreview
}

@Composable
internal fun galleryPreview(uri: Uri, maxEdge: Int): GalleryPreview = key(uri, maxEdge) {
    val context = LocalContext.current
    val state by produceState<GalleryPreview>(GalleryPreview.Loading) {
        value = withContext(Dispatchers.IO) {
            var size: Extent? = null
            PostShotRecrop.loadPreviewBitmap(context, uri, maxEdge) { size = it }?.let {
                GalleryPreview.Loaded(it, checkNotNull(size))
            } ?: GalleryPreview.Failed
        }
    }
    state
}
