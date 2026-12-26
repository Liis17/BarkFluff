package com.barkfluff.client.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import barkfluff.shared.Shared
import com.barkfluff.client.adapter.isFederatedVideo
import coil.ImageLoader
import coil.annotation.ExperimentalCoilApi
import coil.decode.ImageDecoderDecoder
import coil.decode.VideoFrameDecoder
import coil.imageLoader
import coil.memory.MemoryCache
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Size
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Media image requests use endpoint+user-scoped Coil keys and reject stale bind callbacks. */
object ImageLoadHelper {
    private const val SESSION_REQUEST_PARAMETER = "barkfluff.attachment_session_generation"
    private val attachmentUrlCache = ScopedAttachmentUrlCache()

    internal suspend fun refreshExpiredAttachmentUrl(
        cacheKey: String,
        sessionGeneration: Long,
        expiredUrl: String,
    ): String? = attachmentUrlCache.refresh(cacheKey, sessionGeneration, expiredUrl)

    fun loadLocal(
        imageView: ImageView,
        attachment: Shared.MessageAttachment,
        file: File,
        scopeId: String? = FileCache.currentScopeId(),
        cacheFileId: String = attachment.fileId,
        expectedSessionToken: MediaSessionToken? = null,
        onSuccess: (() -> Unit)? = null,
        onError: (() -> Unit)? = null,
    ) {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return
        val token = expectedSessionToken ?: MediaSessionGate.capture(scope) ?: return
        if (token.scopeId != scope || !MediaSessionGate.isCurrent(token)) return
        val key = MediaSessionGate.attachmentCacheKey(scope, cacheFileId)
        imageView.tag = key
        val request = ImageRequest.Builder(imageView.context)
            .data(file)
            .memoryCacheKey(key)
            .diskCacheKey(key)
            .placeholder(imageView.drawable)
            .target(
                onSuccess = { drawable ->
                    if (isBound(imageView, scope, token, key)) {
                        imageView.blurPreview(cacheFileId != attachment.fileId)
                        imageView.setImageDrawable(drawable)
                        onSuccess?.invoke()
                    }
                },
                onError = { if (isBound(imageView, scope, token, key)) onError?.invoke() },
            )
            .size(maxOf(imageView.width, imageView.height, 256).coerceAtMost(1024))
            .apply {
                when (attachment.type) {
                    Shared.MessageAttachmentType.VIDEO -> decoderFactory { result, options, _ -> VideoFrameDecoder(result.source, options) }
                    Shared.MessageAttachmentType.GIF -> decoderFactory(ImageDecoderDecoder.Factory())
                    else -> Unit
                }
            }
            .build()
        AvatarLoader.getImageLoader(imageView.context).enqueue(request)
    }

    /** Synchronously returns an already decoded attachment bitmap from the current scope. */
    fun peekMemory(context: Context, fileId: String, scopeId: String? = FileCache.currentScopeId()): Bitmap? {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return null
        if (!MediaSessionGate.isOpen(scope) || fileId.isBlank()) return null
        return peekMemory(AvatarLoader.getImageLoader(context), MediaSessionGate.attachmentCacheKey(scope, fileId))
    }

    fun peekMemory(loader: ImageLoader, key: String): Bitmap? {
        val memory = loader.memoryCache ?: return null
        val memoryKey = memory.keys.firstOrNull { it.key == key } ?: return null
        return memory[memoryKey]?.bitmap
    }

    /** Caches a just-sent attachment under the active endpoint+user key. */
    suspend fun seedSentAttachment(
        context: Context,
        fileId: String,
        file: File,
        isVideo: Boolean,
        decodePreview: Boolean,
        scopeId: String? = FileCache.currentScopeId(),
    ) {
        val scope = scopeId?.takeIf(String::isNotBlank) ?: return
        val token = MediaSessionGate.capture(scope) ?: return
        val cached = FileCache.adopt(fileId, file, scope) ?: return
        if (!decodePreview || !MediaSessionGate.isCurrent(token)) return
        val key = MediaSessionGate.attachmentCacheKey(scope, fileId)
        AvatarLoader.getImageLoader(context).execute(
            ImageRequest.Builder(context)
                .data(cached)
                .memoryCacheKey(key)
                .diskCacheKey(key)
                .size(1024)
                .apply { if (isVideo) decoderFactory { result, options, _ -> VideoFrameDecoder(result.source, options) } }
                .build()
        )
    }

    private fun ImageView.blurPreview(preview: Boolean) {
        val radius = 8f * resources.displayMetrics.density
        setRenderEffect(if (preview) {
            android.graphics.RenderEffect.createBlurEffect(radius, radius, android.graphics.Shader.TileMode.CLAMP)
        } else null)
    }

    /** A cached preview can be drawn, but only the original replaces the download action. */
    @OptIn(ExperimentalCoilApi::class)
    suspend fun loadCached(
        imageView: ImageView,
        attachment: Shared.MessageAttachment,
        checkOriginalFile: Boolean = true,
    ): Boolean {
        val scope = FileCache.currentScopeId() ?: return false
        val token = MediaSessionGate.capture(scope) ?: return false
        val originalId = if (attachment.isFederatedVideo()) "" else attachment.fileId
        val previewId = attachment.previewFileId.takeUnless { it == attachment.fileId }.orEmpty()
        val fileIds = listOf(originalId, previewId).filter(String::isNotBlank)
        val key = MediaSessionGate.attachmentCacheKey(scope, attachment.fileId)
        imageView.tag = key

        if (checkOriginalFile) for (fileId in fileIds) {
            val file = withContext(Dispatchers.IO) { FileCache.getFile(fileId, scope) } ?: continue
            if (!isBound(imageView, scope, token, key)) return false
            loadLocal(imageView, attachment, file, scope, fileId, token)
            return fileId == originalId
        }

        val keys = fileIds.map { MediaSessionGate.attachmentCacheKey(scope, it) }
        val loaders = listOf(AvatarLoader.getImageLoader(imageView.context), imageView.context.imageLoader).distinct()
        val drawable = try {
            withContext(Dispatchers.IO) {
                for (cacheKey in keys) {
                    for (loader in loaders) {
                        val memory = loader.memoryCache
                        val memoryKey = memory?.keys?.firstOrNull { it.key == cacheKey } ?: MemoryCache.Key(cacheKey)
                        memory?.get(memoryKey)?.bitmap?.let {
                            return@withContext BitmapDrawable(imageView.resources, it) to cacheKey
                        }
                        val snapshot = loader.diskCache?.openSnapshot(cacheKey) ?: continue
                        snapshot.use {
                            val result = loader.execute(
                                ImageRequest.Builder(imageView.context)
                                    .data(it.data.toFile())
                                    .memoryCacheKey(cacheKey)
                                    .diskCacheKey(cacheKey)
                                    .size(1024)
                                    .build()
                            )
                            if (result is SuccessResult) return@withContext result.drawable to cacheKey
                        }
                    }
                }
                null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (!isBound(imageView, scope, token, key)) return false
        if (drawable == null) {
            // A cached preview must not mask an original decoded by the viewer.
            if (!checkOriginalFile && previewId.isNotBlank()) {
                val file = withContext(Dispatchers.IO) { FileCache.getFile(previewId, scope) }
                if (file != null && isBound(imageView, scope, token, key)) {
                    loadLocal(imageView, attachment, file, scope, previewId, token)
                }
            }
            return false
        }
        val original = drawable.second == key
        imageView.blurPreview(!original)
        imageView.setImageDrawable(drawable.first)
        return original
    }

    fun loadByFileId(
        imageView: ImageView,
        fileId: String,
        getUrlCallback: suspend () -> String?,
        onSuccess: (() -> Unit)? = null,
        onError: (() -> Unit)? = null,
        size: Int = 0,
        isVideo: Boolean = false,
        fallbackUrlCallback: (suspend () -> String?)? = null,
        expectedSessionToken: MediaSessionToken? = null,
    ) {
        val scope = FileCache.currentScopeId() ?: return
        val token = expectedSessionToken ?: MediaSessionGate.capture(scope) ?: return
        if (token.scopeId != scope || !MediaSessionGate.isCurrent(token)) return
        val key = MediaSessionGate.attachmentCacheKey(scope, fileId)
        imageView.tag = key

        FileCache.getFile(fileId, scope)?.let { file ->
            loadFromFile(imageView, file, key, scope, token, onSuccess, onError, size, isVideo)
            return
        }

        if (fallbackUrlCallback == null) {
            attachmentUrlCache.get(key, scope, token.generation)?.let { url ->
                loadFromUrl(imageView, url, key, scope, token, onSuccess, onError, size)
                return
            }
        }

        MainScope().launch {
            val url = try {
                withContext(Dispatchers.IO) { getUrlCallback() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (!isBound(imageView, scope, token, key)) return@launch
            if (url.isNullOrBlank()) {
                withContext(Dispatchers.Main) {
                    if (isBound(imageView, scope, token, key)) onError?.invoke()
                }
                return@launch
            }
            if (fallbackUrlCallback == null) {
                attachmentUrlCache.put(
                    cacheKey = key,
                    scopeId = scope,
                    sessionGeneration = token.generation,
                    url = url,
                    isCurrent = { FileCache.currentScopeId() == scope && MediaSessionGate.isCurrent(token) },
                    fetchFreshUrl = getUrlCallback,
                )
            }
            val requestOnError = errorHandler(
                imageView, fallbackUrlCallback, scope, token, key, onError,
            )
            withContext(Dispatchers.Main) {
                if (isBound(imageView, scope, token, key)) {
                    loadFromUrl(imageView, url, key, scope, token, onSuccess, requestOnError, size)
                }
            }
        }
    }

    private fun loadFromFile(
        imageView: ImageView,
        file: File,
        cacheKey: String,
        scope: String,
        token: MediaSessionToken,
        onSuccess: (() -> Unit)?,
        onError: (() -> Unit)?,
        size: Int,
        isVideo: Boolean,
    ) {
        val request = ImageRequest.Builder(imageView.context)
            .data(file)
            .memoryCacheKey(cacheKey)
            .diskCacheKey(cacheKey)
            .crossfade(200)
            .placeholder(imageView.drawable)
            .target(
                onSuccess = { drawable ->
                    if (isBound(imageView, scope, token, cacheKey)) {
                        imageView.setImageDrawable(drawable)
                        onSuccess?.invoke()
                    }
                },
                onError = { if (isBound(imageView, scope, token, cacheKey)) onError?.invoke() },
            )
            .apply {
                if (isVideo) decoderFactory { result, options, _ -> VideoFrameDecoder(result.source, options) }
                else decoderFactory(ImageDecoderDecoder.Factory())
                if (size > 0) size(size) else size(Size.ORIGINAL)
            }
            .build()
        AvatarLoader.getImageLoader(imageView.context).enqueue(request)
    }

    private fun loadFromUrl(
        imageView: ImageView,
        url: String,
        cacheKey: String,
        scope: String,
        token: MediaSessionToken,
        onSuccess: (() -> Unit)?,
        onError: (() -> Unit)?,
        size: Int,
    ) {
        val request = ImageRequest.Builder(imageView.context)
            .data(url)
            .memoryCacheKey(cacheKey)
            .diskCacheKey(cacheKey)
            .setParameter(SESSION_REQUEST_PARAMETER, token.generation)
            .crossfade(200)
            .target(
                onSuccess = { drawable ->
                    if (isBound(imageView, scope, token, cacheKey)) {
                        imageView.setImageDrawable(drawable)
                        onSuccess?.invoke()
                    }
                },
                onError = { if (isBound(imageView, scope, token, cacheKey)) onError?.invoke() },
            )
            .apply { if (size > 0) size(size) else size(Size.ORIGINAL) }
            .build()
        AvatarLoader.getImageLoader(imageView.context).enqueue(request)
    }

    private fun isBound(imageView: ImageView, scope: String, token: MediaSessionToken, key: String): Boolean =
        imageView.tag == key && FileCache.currentScopeId() == scope && MediaSessionGate.isCurrent(token)

    private fun errorHandler(
        imageView: ImageView,
        fallbackUrlCallback: (suspend () -> String?)?,
        scope: String,
        token: MediaSessionToken,
        key: String,
        onError: (() -> Unit)?,
    ): (() -> Unit)? {
        if (fallbackUrlCallback == null) return onError
        return {
            MainScope().launch {
                val fallback = try {
                    withContext(Dispatchers.IO) { fallbackUrlCallback() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                if (!isBound(imageView, scope, token, key)) return@launch
                if (fallback.isNullOrBlank()) {
                    withContext(Dispatchers.Main) { if (isBound(imageView, scope, token, key)) onError?.invoke() }
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    if (isBound(imageView, scope, token, key)) {
                        loadFromUrl(imageView, fallback, key, scope, token, null, onError, 0)
                    }
                }
            }
        }
    }
}
