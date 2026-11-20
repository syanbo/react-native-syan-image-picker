package com.syanpicker

import android.provider.MediaStore
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.UiThreadUtil
import com.facebook.react.module.annotations.ReactModule
import com.facebook.react.modules.core.DeviceEventManagerModule
import com.luck.picture.lib.PictureOnlyCameraFragment
import com.luck.picture.lib.basic.PictureCommonFragment
import com.luck.picture.lib.basic.PictureSelector
import com.luck.picture.lib.config.SelectMimeType
import com.luck.picture.lib.config.SelectModeConfig
import com.luck.picture.lib.entity.LocalMedia
import com.luck.picture.lib.interfaces.OnPermissionsInterceptListener
import com.luck.picture.lib.interfaces.OnResultCallbackListener
import com.luck.picture.lib.permissions.PermissionChecker
import com.luck.picture.lib.permissions.PermissionConfig
import com.syanpicker.engine.DeclaredPermissionInterceptor
import com.syanpicker.engine.GlideImageEngine
import com.syanpicker.engine.ImageCompressEngine
import com.syanpicker.engine.SandboxEngine
import com.syanpicker.engine.UCropEngine
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@ReactModule(name = RNSyanImagePickerModule.NAME)
class RNSyanImagePickerModule(
    reactContext: ReactApplicationContext,
) : ReactContextBaseJavaModule(reactContext) {

    companion object {
        const val NAME = "RNSyanImagePicker"

        private const val GRID_SPAN_COUNT = 4

        /**
         * 与 PictureSelector v3.11.3 `DoubleUtils.TIME` 的防重复点击窗口保持一致。
         *
         * 它的 `forResult()` 第一件事就是 `isFastDoubleClick()`，窗口内的调用会被
         * **静默丢弃** —— 而那时我们已经建好了 PendingRequest，promise 就永远挂住了。
         * 所以这里在启动之前先自己挡一道，把失败变成明确的 BUSY。
         */
        private const val LAUNCH_DEBOUNCE_MS = 600L

        private const val PERMISSION_DENIED_MESSAGE = "用户拒绝了所需的媒体或相机权限"

        /** 与 TS 侧 SY_PROGRESS_EVENT 必须一致。 */
        private const val PROGRESS_EVENT = "RNSyanImagePicker:progress"

        @Volatile
        private var hostPermissionInterceptor: OnPermissionsInterceptListener? = null

        /**
         * 宿主接管相册、相机的权限申请，例如先显示用途说明、拒绝后引导去设置。
         *
         * 用户拒绝时本库仍 reject `PERMISSION_DENIED`。传 null 恢复默认。
         */
        @JvmStatic
        fun setPermissionsInterceptListener(listener: OnPermissionsInterceptListener?) {
            hostPermissionInterceptor = listener
        }

        private fun permissionInterceptor(): OnPermissionsInterceptListener =
            hostPermissionInterceptor ?: DeclaredPermissionInterceptor
    }

    /** 进度监听者计数。为 0 时一条事件也不发，不订阅的调用方零开销。 */
    private val progressListenerCount = AtomicInteger(0)

    private val launchGate = LaunchGate(LAUNCH_DEBOUNCE_MS) {
        SystemClock.elapsedRealtime()
    }

    /**
     * 结果映射（解码、base64、封面抽帧）跑在这里。
     *
     * 老实现写的是 `new Thread(...).run()` —— `.run()` 是同步调用，线程压根没启动，
     * 于是所有解码和 base64 都堵在 UI 线程上。这里用真正的后台线程。
     *
     * 用守护线程是为了不覆写任何生命周期方法：`onCatalystInstanceDestroy` 在新版
     * RN 中已移除，而 `invalidate` 在 RN 0.67 上还不存在，覆写任何一个都会让某一端
     * 编译失败。守护线程不会阻止进程退出，因此不需要显式 shutdown。
     */
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "syan-image-picker").apply { isDaemon = true }
    }

    private val systemPicker = SystemImagePicker(reactContext, worker) { completed, total ->
        emitProgress("processing", completed, total)
    }

    override fun getName(): String = NAME

    /* ---------------------------------------------------------------------- */
    /* 相册                                                                    */
    /* ---------------------------------------------------------------------- */

    @ReactMethod
    fun pickImage(options: ReadableMap?, promise: Promise) {
        val activity = requireActivity(promise) ?: return
        val request = ImageRequest.from(options)
        // 每次请求一个独立句柄，回调闭包独占持有，天然不会串到别的请求上。
        val pending = beginRequest(promise) ?: return
        launchOnUiThread(activity, pending, "无法打开选择器") {
            // Android 16 起由系统文件选择器兜底，不再退回需要存储权限的应用内相册。
            if (systemPicker.shouldUse(activity, request) &&
                systemPicker.launch(activity, request, pending)
            ) {
                return@launchOnUiThread
            }
            withGalleryPermission(activity, SelectMimeType.ofImage(), pending) {
                PictureSelector.create(activity)
                    .openGallery(SelectMimeType.ofImage())
                    .setPermissionsInterceptListener(permissionInterceptor())
                    .setImageEngine(GlideImageEngine)
                    .setSandboxFileEngine(SandboxEngine)
                    .setSelectorUIStyle(
                        SelectorStyle.build(request.wechatStyle, request.showSelectionIndex),
                    )
                    .setMaxSelectNum(request.maxCount)
                    .setMinSelectNum(request.minCount)
                    .setSelectionMode(
                        if (request.maxCount > 1) SelectModeConfig.MULTIPLE
                        else SelectModeConfig.SINGLE,
                    )
                    .setImageSpanCount(GRID_SPAN_COUNT)
                    .setQuerySortOrder(sortOrder(request.sortAscending))
                    .setFilterMaxFileSize(request.maxFileSize.toLong())
                    .setSelectMinFileSize(request.minFileSize.toLong())
                    .isDisplayCamera(request.showCameraButton)
                    .isGif(request.allowGif)
                    // 这三项 PictureSelector 默认就是 true，这里显式透传用户选择。
                    // 与 isGif 一样，都是**查询层**过滤 —— 不满足的项根本不出现在列表里。
                    .isWebp(request.allowWebp)
                    .isBmp(request.allowBmp)
                    .isHeic(request.allowHeic)
                    .isOriginalControl(request.allowOriginal)
                    .setSelectedData(toLocalMedia(request.selectedUris))
                    .setPermissionDeniedListener { fragment, _, _, _ ->
                        rejectPermission(pending, fragment)
                    }
                    .apply {
                        if (request.compress.enabled) {
                            setCompressEngine(ImageCompressEngine(request.compress))
                        }
                        // 裁剪只在单选时有意义 —— 多选时 UCrop 的多图流程与本库的
                        // 结果契约对不上，直接忽略，并已在类型注释中写明。
                        if (request.crop.enabled && request.maxCount == 1) {
                            setCropEngine(UCropEngine(request.crop))
                        }
                    }
                    .forResult(imageListener(pending, request.includeBase64, request.keepOriginal))
            }
        }
    }

    @ReactMethod
    fun pickVideo(options: ReadableMap?, promise: Promise) {
        val activity = requireActivity(promise) ?: return
        val request = VideoRequest.from(options)
        val pending = beginRequest(promise) ?: return
        launchOnUiThread(activity, pending, "无法打开选择器") {
            withGalleryPermission(activity, SelectMimeType.ofVideo(), pending) {
                PictureSelector.create(activity)
                    .openGallery(SelectMimeType.ofVideo())
                    .setPermissionsInterceptListener(permissionInterceptor())
                    .setImageEngine(GlideImageEngine)
                    .setSandboxFileEngine(SandboxEngine)
                    .setMaxSelectNum(request.maxCount)
                    .setMinSelectNum(request.minCount)
                    .setSelectionMode(
                        if (request.maxCount > 1) SelectModeConfig.MULTIPLE
                        else SelectModeConfig.SINGLE,
                    )
                    .setImageSpanCount(GRID_SPAN_COUNT)
                    .setQuerySortOrder(sortOrder(request.sortAscending))
                    .setFilterMaxFileSize(request.maxFileSize.toLong())
                    .setSelectMinFileSize(request.minFileSize.toLong())
                    .isDisplayCamera(request.showCameraButton)
                    .setFilterVideoMaxSecond(request.maxDuration)
                    .setFilterVideoMinSecond(request.minDuration)
                    .setSelectedData(toLocalMedia(request.selectedUris))
                    .setPermissionDeniedListener { fragment, _, _, _ ->
                        rejectPermission(pending, fragment)
                    }
                    .forResult(videoListener(pending))
            }
        }
    }

    /* ---------------------------------------------------------------------- */
    /* 相机                                                                    */
    /* ---------------------------------------------------------------------- */

    @ReactMethod
    fun captureImage(options: ReadableMap?, promise: Promise) {
        val activity = requireActivity(promise) ?: return
        val request = CaptureImageRequest.from(options)
        val pending = beginRequest(promise) ?: return
        launchOnUiThread(activity, pending, "无法打开相机") {
            detachHostCameraFragment(activity)
            PictureSelector.create(activity)
                .openCamera(SelectMimeType.ofImage())
                .setPermissionsInterceptListener(permissionInterceptor())
                .setSandboxFileEngine(SandboxEngine)
                .setPermissionDeniedListener { fragment, _, _, _ ->
                    rejectPermission(pending, fragment)
                }
                .apply {
                    if (request.compress.enabled) {
                        setCompressEngine(ImageCompressEngine(request.compress))
                    }
                    if (request.crop.enabled) {
                        setCropEngine(UCropEngine(request.crop))
                    }
                }
                // 必须走独立透明 Activity。forResult() 会把相机 Fragment 嵌进 RN
                // 宿主；相机 Intent 起不来时界面毫无变化，回调也不来，闸门永久 BUSY。
                .forResultActivity(imageListener(pending, request.includeBase64, request.keepOriginal))
        }
    }

    @ReactMethod
    fun captureVideo(options: ReadableMap?, promise: Promise) {
        val activity = requireActivity(promise) ?: return
        val request = CaptureVideoRequest.from(options)
        val pending = beginRequest(promise) ?: return
        launchOnUiThread(activity, pending, "无法打开相机") {
            detachHostCameraFragment(activity)
            PictureSelector.create(activity)
                .openCamera(SelectMimeType.ofVideo())
                .setPermissionsInterceptListener(permissionInterceptor())
                .setSandboxFileEngine(SandboxEngine)
                .setRecordVideoMaxSecond(request.recordDuration)
                .setPermissionDeniedListener { fragment, _, _, _ ->
                    rejectPermission(pending, fragment)
                }
                .forResultActivity(videoListener(pending))
        }
    }

    /* ---------------------------------------------------------------------- */
    /* 进度事件                                                                */
    /* ---------------------------------------------------------------------- */

    /**
     * NativeEventEmitter 要求原生模块提供这两个桩方法 —— RN 0.67 上缺了会在
     * 控制台刷告警。它们只用来维护监听计数。
     */
    @ReactMethod
    fun addListener(eventName: String) {
        progressListenerCount.incrementAndGet()
    }

    @ReactMethod
    fun removeListeners(count: Double) {
        progressListenerCount.addAndGet(-count.toInt().coerceAtLeast(0))
            .coerceAtLeast(0)
            .let { progressListenerCount.set(it) }
    }

    private fun emitProgress(phase: String, completed: Int, total: Int) {
        if (progressListenerCount.get() <= 0) return

        val payload = Arguments.createMap().apply {
            putString("phase", phase)
            putInt("completed", completed)
            putInt("total", total)
        }
        runCatching {
            reactApplicationContext
                .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                .emit(PROGRESS_EVENT, payload)
        }
    }

    /* ---------------------------------------------------------------------- */
    /* 缓存                                                                    */
    /* ---------------------------------------------------------------------- */

    @ReactMethod
    fun clearCache(promise: Promise) {
        worker.execute {
            runCatching { Cache.clear(reactApplicationContext) }
            promise.resolve(null)
        }
    }

    /* ---------------------------------------------------------------------- */
    /* 内部                                                                    */
    /* ---------------------------------------------------------------------- */

    /**
     * PictureSelector 需要 FragmentActivity。RN 的宿主 Activity 通常是
     * ReactActivity（继承自 AppCompatActivity），但 App 在后台或正在重建时
     * currentActivity 可能为 null —— 老实现在这里不判空，直接 NPE。
     */
    private fun requireActivity(promise: Promise): FragmentActivity? {
        // 走 ReactContext 而不是模块自身的 getCurrentActivity()：后者自 RN 0.80
        // 起已标记废弃。ReactContext.getCurrentActivity() 是一直存在的 Java 方法，
        // 从 RN 0.67 到最新版都可用，且不会触发废弃告警。
        val activity = reactApplicationContext.getCurrentActivity() as? FragmentActivity
        if (activity == null) {
            promise.reject(
                SyanErrorCode.NO_ACTIVITY.name,
                "当前没有可用的 Activity，无法打开选择器（App 可能处于后台）",
            )
        }
        return activity
    }

    /**
     * 开始一次相册/相机请求。闸门占用失败时 reject BUSY 并返回 null。
     */
    private fun beginRequest(promise: Promise): PendingRequest? {
        val token = launchGate.begin() ?: run {
            rejectBusy(promise)
            return null
        }
        return PendingRequest(promise) { _ -> launchGate.finish(token) }
    }

    private fun rejectBusy(promise: Promise) {
        promise.reject(
            SyanErrorCode.BUSY.name,
            "选择器正在使用中，或两次调用间隔过短（<${LAUNCH_DEBOUNCE_MS}ms）",
        )
    }

    /**
     * 清掉上次误用 forResult() 嵌进宿主的相机 Fragment，避免叠一层空壳。
     */
    private fun detachHostCameraFragment(activity: FragmentActivity) {
        val manager = activity.supportFragmentManager
        val leftover = manager.findFragmentByTag(PictureOnlyCameraFragment.TAG) ?: return
        manager.beginTransaction().remove(leftover).commitAllowingStateLoss()
    }

    /**
     * 用户拒绝媒体或相机权限。
     *
     * 除了 reject，**还必须把选择器关掉**：装了自定义 denied 监听之后，
     * PictureSelector 就不再走自己那套"弹窗引导去设置"的默认流程，界面会一直
     * 停在那里 —— JS 已经收到 PERMISSION_DENIED，原生 UI 却还盖在 App 上。
     */
    private fun rejectPermission(pending: PendingRequest, fragment: Fragment?) {
        pending.reject(SyanErrorCode.PERMISSION_DENIED, PERMISSION_DENIED_MESSAGE)

        // forResult(listener) 起的是 PictureSelector 自己的 SupporterActivity，
        // 关掉它不会影响宿主 App 的 Activity。
        when (fragment) {
            is PictureCommonFragment -> fragment.onKeyBackFragmentFinish()
            else -> fragment?.activity?.finish()
        }
    }

    /**
     * 在主线程打开选择器。
     *
     * startActivity 会遍历宿主页面的视图树（cancelPendingInputEvents）。在 native modules
     * 线程调用时，主线程可能正在改同一棵树（例如收起"相册 / 拍照"弹窗），偶发
     * "View.dispatchCancelPendingInputEvents() on a null object reference"。
     */
    private fun launchOnUiThread(
        activity: FragmentActivity,
        pending: PendingRequest,
        failMessage: String,
        launch: () -> Unit,
    ) {
        UiThreadUtil.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) {
                pending.cancel()
                return@runOnUiThread
            }
            try {
                launch()
            } catch (t: Throwable) {
                pending.reject(SyanErrorCode.EXPORT_FAILED, t.message ?: failMessage)
            }
        }
    }

    /**
     * 有宿主拦截器且还没有读权限时，先申请权限，拿到后再打开应用内相册。
     * 见 [PermissionPreflight]。必须在主线程调用。
     */
    private fun withGalleryPermission(
        activity: FragmentActivity,
        mimeType: Int,
        pending: PendingRequest,
        launch: () -> Unit,
    ) {
        val interceptor = hostPermissionInterceptor
        if (interceptor == null || PermissionChecker.isCheckReadStorage(mimeType, activity)) {
            launch()
            return
        }
        PermissionPreflight.request(
            activity,
            interceptor,
            PermissionConfig.getReadPermissionArray(activity, mimeType),
        ) { granted ->
            try {
                when {
                    !granted -> pending.reject(
                        SyanErrorCode.PERMISSION_DENIED,
                        PERMISSION_DENIED_MESSAGE,
                    )
                    activity.isFinishing || activity.isDestroyed -> pending.cancel()
                    else -> launch()
                }
            } catch (t: Throwable) {
                pending.reject(SyanErrorCode.EXPORT_FAILED, t.message ?: "无法打开选择器")
            }
        }
    }

    private fun sortOrder(ascending: Boolean): String =
        MediaStore.MediaColumns.DATE_MODIFIED + if (ascending) " ASC" else " DESC"

    /**
     * 由结果中的 assetId 还原选中项。
     *
     * assetId 是原始 MediaStore 资源标识（`content://` 或原始路径）；结果里的 uri
     * 指向的是压缩/裁剪产物，用它匹配不回相册条目。
     */
    private fun toLocalMedia(identifiers: List<String>): List<LocalMedia> =
        identifiers.mapNotNull { identifier ->
            val path = identifier.removePrefix("file://")
            runCatching {
                LocalMedia.generateLocalMedia(reactApplicationContext, path)
            }.getOrNull()
        }

    private fun imageListener(
        pending: PendingRequest,
        includeBase64: Boolean,
        keepOriginal: Boolean,
    ) =
        object : OnResultCallbackListener<LocalMedia> {
            override fun onResult(result: ArrayList<LocalMedia>?) {
                val media = result.orEmpty()
                if (media.isEmpty()) {
                    pending.cancel()
                    return
                }
                worker.execute {
                    try {
                        pending.resolve(
                            ResultMapper.mapImages(
                                reactApplicationContext,
                                media,
                                includeBase64,
                                keepOriginal,
                            ) { completed, total ->
                                emitProgress("processing", completed, total)
                            },
                        )
                    } catch (t: Throwable) {
                        pending.reject(
                            SyanErrorCode.EXPORT_FAILED,
                            t.message ?: "处理选中的图片失败",
                        )
                    }
                }
            }

            override fun onCancel() = pending.cancel()
        }

    private fun videoListener(pending: PendingRequest) =
        object : OnResultCallbackListener<LocalMedia> {
            override fun onResult(result: ArrayList<LocalMedia>?) {
                val media = result.orEmpty()
                if (media.isEmpty()) {
                    pending.cancel()
                    return
                }
                worker.execute {
                    try {
                        pending.resolve(
                            ResultMapper.mapVideos(reactApplicationContext, media) { done, total ->
                                emitProgress("exporting", done, total)
                            },
                        )
                    } catch (t: Throwable) {
                        pending.reject(
                            SyanErrorCode.EXPORT_FAILED,
                            t.message ?: "处理选中的视频失败",
                        )
                    }
                }
            }

            override fun onCancel() = pending.cancel()
        }
}
