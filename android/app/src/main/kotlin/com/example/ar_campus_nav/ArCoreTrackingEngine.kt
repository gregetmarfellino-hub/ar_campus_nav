package com.example.ar_campus_nav

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.os.SystemClock
import android.util.Log
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import org.json.JSONObject
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.AugmentedImage
import com.google.ar.core.AugmentedImageDatabase
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class ArCoreTrackingEngine(
    private val activity: Activity,
    private val poseSinkProvider: () -> EventChannel.EventSink?,
    private val onNavigationClosed: (() -> Unit)? = null,
) : GLSurfaceView.Renderer {
    data class RoutePoint(
        val rightMeters: Float,
        val forwardMeters: Float,
        val upMeters: Float = 0f,
        val checkpointRelativeUp: Float? = null,
        val floor: Int = 1,
        val label: String,
        val semantic: Boolean,
    ) {
        companion object {
            fun decode(item: Map<String, Any?>, heightAware: Boolean): RoutePoint {
                fun number(name: String) = (item[name] as Number).toFloat().also { require(it.isFinite()) }
                return RoutePoint(
                    rightMeters = number("right"),
                    forwardMeters = number("forward"),
                    upMeters = if (heightAware || item["up"] != null) number("up") else 0f,
                    checkpointRelativeUp = (item["checkpoint_relative_up"] as? Number)?.toFloat(),
                    floor = (item["floor"] as? Number)?.toInt() ?: 1,
                    label = item["label"]?.toString() ?: "Route point",
                    semantic = item["semantic"] as? Boolean ?: false,
                )
            }
        }
    }

    /** One locally recorded XYZ sample from the SAME active ARCore session. */
    data class Continuous3DTracePoint(
        val rightMeters: Float,
        val forwardMeters: Float,
        val upMeters: Float,
        val label: String,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val backgroundRenderer = ArCameraBackgroundRenderer()
    private val breadcrumbRenderer = ArBreadcrumbRenderer()
    private val qrPlacementRenderer = ArQrPlacementPreviewRenderer()

    private var session: Session? = null
    private var surfaceView: GLSurfaceView? = null
    private var navigationOverlay: FrameLayout? = null
    @Volatile private var continuous3DPreviewEnabled = false
    @Volatile private var continuous3DPreviewPoints: List<Continuous3DTracePoint> =
        emptyList()
    private var continuous3DPreviewOverlay: FrameLayout? = null
    private var continuous3DPreviewStatus: TextView? = null
    private var navigationStatusText: TextView? = null
    private var navigationScanProgressBar: ProgressBar? = null
    private var navigationScanProgressLabel: TextView? = null
    private var navigationScanDiagnosticsText: TextView? = null
    private var navigationScanProgressCard: View? = null
    private var navigationCopyDiagnosticsButton: Button? = null
    private var navigationArrowText: TextView? = null
    private var navigationAlignButton: Button? = null
    private var navigationQuickAlignButton: Button? = null
    private var navigationReanchorButton: Button? = null
    private var navigationExitButton: Button? = null

    // Prefer a tracked surface so the QR has the same depth as its surroundings.
    // Free-floating placement remains an explicit option for standalone portals.
    private var qrPlacementOverlay: FrameLayout? = null
    private var qrPlacementStatusText: TextView? = null
    private var qrPlacementDistanceText: TextView? = null
    private var qrPlacementDistanceRow: View? = null
    private var qrPlacementSnapButton: Button? = null
    private var qrPlacementAimView: TextView? = null
    @Volatile private var qrPlacementSnapToSurface = true
    private var qrPlacementButton: Button? = null
    private var qrPlacementExtraButton: Button? = null
    @Volatile private var qrPlacementMode = false
    // V13: checkpoint capture can happen anywhere along a V11 3D recording.
    // NEVER rebase the shared mapping origin when this flag is enabled.
    private var qrPlacementPreserveFrame = false
    private var qrCheckpointWorldAnchor: Anchor? = null
    @Volatile private var qrPlacementRequested = false
    @Volatile private var qrPlacementDistanceMeters = 1.0f
    @Volatile private var placementScanner: EntranceScanner? = null
    private var sceneMarkerPose: Pose? = null
    @Volatile private var showSceneQr = true
    @Volatile private var routeScenes = emptyList<RouteScene>()
    @Volatile private var selectedScene: RouteScene? = null
    @Volatile private var requestedScene: RouteScene? = null
    @Volatile private var findMe: FindMe? = null
    private var findRequest: FindMe.Request? = null
    private var findStartedAt = 0L
    private var findNextAttempt = 0L
    private var guideTitle: TextView? = null
    private var guideCaption: TextView? = null
    @Volatile private var installedStartId: String? = null
    private var regularEntranceSearch = false
    @Volatile private var navigationScanner: EntranceScanner? = null
    private var scenePhotoView: android.widget.ImageView? = null
    @Volatile private var qrPlacementLocked = false
    private var qrPlacementLockedPayload: Map<String, Any>? = null
    @Volatile private var offlineReferenceCaptureRequested = false
    @Volatile private var offlineCaptureDeadlineMs = 0L
    private var offlineCaptureLastAttemptMs = 0L
    private var offlineReferenceCaptured = false
    @Volatile private var offlineExtraCaptureRequested = false
    private var offlineExtraReferenceCaptured = false
    private var qrPlacementTrackingReady = false
    @Volatile private var qrPlacementReadinessMessage: String? = null
    private var qrPlacementBitmap: Bitmap? = null
    private var qrPlacementWidthMeters = 0.16f
    private var qrPlacementCompletion: ((Map<String, Any>?) -> Unit)? = null

    // Once PLACE QR HERE is confirmed, the start marker becomes a real ARCore
    // Anchor. From that point on its pose is no longer derived from the live
    // camera, and the mapping frame is rebased to this anchor.
    private var mappingStartWorldAnchor: Anchor? = null
    private var mappingStartQrVisible = false
    private var mappingStartQrWidthMeters = 0.16f

    // Physical start QR localization for mapping. The image database is loaded
    // before the ARCore session starts, then the mapper camera waits for this
    // real-world QR and uses its measured center + outward normal as the
    // persistent mapping frame.
    private var mappingVisualAnchorBitmap: Bitmap? = null
    private var mappingVisualAnchorWidthMeters = 0f
    private var mappingVisualAnchorLabel = ""
    private var mappingVisualAnchorEnabled = false
    private var mappingVisualOverlay: FrameLayout? = null
    private var mappingVisualStatusText: TextView? = null
    private var mappingVisualLastHudText: String? = null
    private var mappingVisualSampleCount = 0
    private var mappingVisualPositionX = 0f
    private var mappingVisualPositionY = 0f
    private var mappingVisualPositionZ = 0f
    private var mappingVisualForwardX = 0f
    private var mappingVisualForwardZ = 0f
    private val mappingVisualSamplesRequired = 6
    private val mappingVisualImageName = "ar_mapping_start_qr"

    private var cameraTextureId: Int = 0

    // Tracking/mapping origin: gravity-horizontal frame.
    // This intentionally ignores the phone's pitch/roll at startup.
    private var trackingOriginPosition: FloatArray? = null
    private var trackingForwardX = 0f
    private var trackingForwardZ = -1f
    private var trackingRightX = 1f
    private var trackingRightZ = 0f

    // Navigation alignment frame. The physical origin is a real ARCore
    // Anchor; route basis vectors live in that anchor-local X/Z plane.
    private var navigationWorldAnchor: Anchor? = null
    // V21: one nearby active anchor plus at most one pending handoff.
    // Offset is expressed in the original, verified map coordinate frame.
    private var navigationChunkOffset = floatArrayOf(0f, 0f, 0f)
    private var navigationPendingAnchor: Anchor? = null
    private var navigationPendingOffset: FloatArray? = null
    private var navigationPendingSince = 0L
    private var navigationPendingStableFrames = 0
    private var navigationChunkRetryAfter = 0L
    // Fixed world height of the visible AR path. Estimated once at relocalization
    // from the actual phone pose; never tied to the floating QR's elevation.
    private var navigationRouteWorldY: Float? = null
    // V17's 3D ribbon uses this ONE validated floor height as its base.
    // Every saved point adds its own measured relative elevation. It is
    // never re-flattened to newly detected planes while climbing stairs.
    private var navigationHeightAware = false
    private var navigationStartCameraLocalUp: Float? = null
    private var navigationRouteAnchorLocalY: Float? = null
    private var navigationFloorTargetY: Float? = null
    private var navigationFloorVerified = false
    private var navigationForwardX = 0f
    private var navigationForwardZ = -1f
    private var navigationRightX = 1f
    private var navigationRightZ = 0f

    private var latestCameraPose: Pose? = null
    private var sessionResumed = false
    private var started = false
    private var lastEmitNanos = 0L
    private var lastHudNanos = 0L

    // Camera tracking status is state-like, not frame-like.  Without this
    // guard PAUSED/STOPPED was being pushed over the EventChannel every GL
    // frame, which could flood Flutter and make the mapper look frozen.
    private var lastCameraTrackingState: String? = null
    private var lastCameraTrackingReason: String? = null

    private var navigationMode = false
    private var navigationAligned = false
    private var alignmentRequested = false
    @Volatile private var navigationQuickAlignRequested = false
    @Volatile private var navigationManualResetRequested = false

    // Visual QR localization. Flutter supplies the exact QR bitmap shown to
    // users plus its physical printed width. ARCore detects that same planar
    // image and gives us a metric 6DoF pose.
    private var navigationVisualAnchorBitmap: Bitmap? = null
    private var navigationVisualAnchorWidthMeters = 0f
    private var navigationVisualAnchorLabel = ""
    private var navigationVisualRouteOffsetDegrees = 0f
    private var navigationVisualAnchorEnabled = false
    private var navigationVisualSetupWarning: String? = null
    private var navigationVisualSampleCount = 0
    private var navigationVisualPositionX = 0f
    private var navigationVisualPositionZ = 0f
    private var navigationVisualForwardX = 0f
    private var navigationVisualForwardZ = 0f
    private val navigationVisualSamplesRequired = 6
    private val navigationVisualImageName = "ar_nav_visual_anchor"

    // Offline natural-scene relocalization. This is invisible to the user:
    // the saved entrance image is recognized locally, then the virtual QR
    // start pose is reconstructed from the stored reference->start transform.
    private var navigationOfflineReferenceBitmap: Bitmap? = null
    private var navigationOfflineReferenceWidthMeters = 0f
    private var navigationOfflineStartOffsetX = 0f
    private var navigationOfflineStartOffsetY = 0f
    private var navigationOfflineStartOffsetZ = 0f
    private var navigationOfflineStartForwardX = 0f
    private var navigationOfflineStartForwardY = 0f
    private var navigationOfflineStartForwardZ = -1f
    private var navigationOfflineEnabled = false
    // V13 saved 3D maps cannot silently fall back to an unverified camera pose.
    private var navigationVerifiedOfflineRequired = false
    @Volatile private var navigationOfflineRescanRequested = false
    private var navigationOfflineSampleCount = 0
    private var navigationOfflinePositionX = 0f
    private var navigationOfflinePositionY = 0f
    private var navigationOfflinePositionZ = 0f
    private var navigationOfflineForwardX = 0f
    private var navigationOfflineForwardZ = 0f
    // This is verification progress, NOT a calibrated probability of accuracy.
    // Keep a short sliding pose window and tolerate brief ARCore image dropouts.
    private val navigationOfflineSamplesRequired = 12
    private val navigationOfflineMaxSamples = 18
    private val navigationOfflineMinObservationNanos = 700_000_000L
    private val navigationOfflineViewpointMeters = 0.07f
    // Image FULL_TRACKING may briefly disappear when the user tilts the phone.
    private val navigationOfflineReferenceGraceNanos = 2_000_000_000L
    // Consecutive video frames are highly correlated. Sampling every 70ms
    // makes a 12-sample consensus span ~0.8 seconds instead of ~0.2 seconds.
    private val navigationOfflineMinSampleIntervalNanos = 70_000_000L
    private val navigationOfflinePoseSamples =
        java.util.ArrayDeque<OfflineStartEstimate>()
    // Keep an independent challenger hypothesis for persistent heading jumps.
    // Never merge mutually inconsistent estimates into a confident lock.
    private val navigationOfflineChallengerSamples =
        java.util.ArrayDeque<OfflineStartEstimate>()
    private var navigationOfflineChallengerFirstSampleNanos = 0L
    private var navigationOfflineChallengerFirstCameraX = 0f
    private var navigationOfflineChallengerFirstCameraZ = 0f
    private var navigationOfflineChallengerReferenceNormal =
        floatArrayOf(0f, 0f, 1f)
    private var navigationOfflineChallengerBaseline = 0f
    private var navigationOfflineLastObservedNanos = 0L
    private var navigationOfflinePoseOutliers = 0
    private var navigationOfflineLastProcessedNanos = 0L
    private var navigationOfflineFreshSamplesAfterLoss = 0
    private var navigationOfflineIndependentReferenceAgreements = 0
    private var navigationOfflineTotalOutliers = 0
    private var navigationOfflineTotalHypothesisSwitches = 0
    private var navigationOfflineTotalReferenceLosses = 0
    private var navigationOfflineTotalAcceptedLocks = 0
    private var navigationOfflineTotalReferenceDisagreements = 0
    private var navigationOfflineLastAcceptedLockSummary: String? = null
    private var navigationOfflineLastRelockComparison: String? = null
    private var navigationOfflineCandidateImageName: String? = null
    private var navigationOfflineFirstSampleNanos = 0L
    private var navigationOfflineLastSampleNanos = 0L
    private var navigationOfflineFirstCameraX = 0f
    private var navigationOfflineFirstCameraY = 0f
    private var navigationOfflineFirstCameraZ = 0f
    private var navigationOfflineFirstReferenceNormal = floatArrayOf(0f, 0f, 1f)
    private var navigationOfflineMaxCameraBaseline = 0f
    // A short-lived, single automatic re-lock is safer than leaving a newly
    // created paused anchor in limbo, but must never move an active route.
    private var navigationOfflineLastLockNanos = 0L
    private var navigationOfflineAnchorPausedSinceNanos = 0L
    private var navigationOfflineAutoRecoveryAttempts = 0
    // World XYZ can only be compared while the SAME ARCore session persists.
    // These logs measure localization behavior, not absolute building accuracy.
    private var navigationPreviousOfflineLockPose: Pose? = null
    private var navigationOfflineLastProgressUpdateNanos = 0L
    // Display the highest evidence completeness within the SAME hypothesis;
    // individual noisy frames must not make the bar bounce backwards.
    private var navigationOfflineBestDisplayProgress = 0
    private var navigationOfflineLastDiagnosticSampleNanos = 0L
    private var navigationOfflineLastDiagnosticReason: String? = null
    private var navigationOfflineLastDiagnosticReasonAtMillis = 0L
    private val navigationOfflineDiagnosticLines = java.util.ArrayDeque<String>()
    private val navigationOfflineDiagnosticCapacity = 300
    private val navigationOfflineDiagnosticTag = "ARNavLocalization"
    private val navigationOfflineImageName = "ar_nav_offline_start"
    private val navigationOfflineExtraImageName = "ar_nav_offline_start_extra"
    private data class OfflineExtraReference(
        val bitmap: Bitmap,
        val widthMeters: Float,
        val offsetX: Float,
        val offsetY: Float,
        val offsetZ: Float,
        val forwardX: Float,
        val forwardY: Float,
        val forwardZ: Float,
    )
    private var navigationOfflineExtraReference: OfflineExtraReference? = null
    @Volatile private var navigationStartMarkerBitmap: Bitmap? = null

    // Pass 8.5 robust alignment.
    // Translation is fixed at Point A, but direction is no longer inferred from
    // one fragile A->B vector. We collect a short ARCore trajectory and fit its
    // dominant horizontal direction, then reject curved/unstable calibration.
    private var navigationCalibrationStart: FloatArray? = null
    private var navigationCalibrationReady = false
    private val navigationCalibrationSamples = ArrayList<FloatArray>()
    private var navigationCalibrationPathMeters = 0f
    private var navigationCalibrationLastSample: FloatArray? = null
    private val navigationCalibrationMinMeters = 2.00f
    private val navigationCalibrationMinSamples = 10
    private val navigationCalibrationMinStraightness = 0.86f
    private val navigationCalibrationMaxLateralRmsMeters = 0.42f

    // Once navigation is aligned the venue->AR transform is locked. If ARCore
    // pauses, resumes with a large discontinuity, or produces impossible pose
    // jumps, guidance freezes instead of silently moving the whole venue.
    private var navigationTrackingLost = false
    private var navigationTrackingLostAtNanos = 0L
    private var navigationPositionUncertain = false
    private var navigationLastAcceptedPosition: FloatArray? = null
    private var navigationLastAcceptedTimestampNanos = 0L
    private var navigationRejectedJumpCount = 0
    // Long-route failsafe: stop incorrect directions after sustained
    // disagreement with the saved path. NEVER silently jump waypoint indices.
    private var navigationRouteMismatchSinceNanos = 0L
    private val navigationRouteMismatchHoldNanos = 4_000_000_000L
    private val navigationRecoveryMaxJumpMeters = 1.75f
    private val navigationJumpBaseMeters = 0.80f
    private val navigationMaxPlausibleSpeedMps = 4.50f

    private var navigationDestination = ""
    private var navigationStartLabel = "Route start"
    private var navigationAnchorLocalized = false
    private var routeWindow: RouteWindow? = null
    private var lastProgressLog = 0L
    private var navigationPoints: List<RoutePoint> = emptyList()
        set(value) {
            field = value
            routeWindow = if (navigationHeightAware && value.size >= 2) {
                RouteWindow(value.map { floatArrayOf(it.rightMeters, it.upMeters, it.forwardMeters) })
            } else null
        }
    private var activeRouteIndex = 1
    private var navigationArrivalShown = false

    fun availabilityLabel(): String {
        return try {
            when (ArCoreApk.getInstance().checkAvailability(activity)) {
                ArCoreApk.Availability.SUPPORTED_INSTALLED ->
                    "SUPPORTED_INSTALLED"
                ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD ->
                    "SUPPORTED_APK_TOO_OLD"
                ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED ->
                    "SUPPORTED_NOT_INSTALLED"
                ArCoreApk.Availability.UNKNOWN_CHECKING ->
                    "CHECKING"
                ArCoreApk.Availability.UNKNOWN_TIMED_OUT ->
                    "CHECK_TIMED_OUT"
                ArCoreApk.Availability.UNKNOWN_ERROR ->
                    "CHECK_ERROR"
                ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE ->
                    "UNSUPPORTED"
            }
        } catch (error: Exception) {
            "ERROR:${error.javaClass.simpleName}"
        }
    }

    fun start(): String {
        navigationMode = false
        navigationHeightAware = false
        clearVisualAnchorConfiguration()
        clearMappingVisualAnchorConfiguration()
        return startSession()
    }

    fun startMappingWithVisualAnchor(
        visualAnchorPng: ByteArray,
        visualAnchorWidthMeters: Float,
        visualAnchorLabel: String,
    ): String {
        navigationMode = false
        navigationHeightAware = false
        clearVisualAnchorConfiguration()
        clearMappingVisualAnchorConfiguration()

        val bitmap = BitmapFactory.decodeByteArray(
            visualAnchorPng,
            0,
            visualAnchorPng.size,
        ) ?: return "MAPPING_QR_DECODE_FAILED"

        mappingVisualAnchorBitmap = bitmap
        mappingVisualAnchorWidthMeters = visualAnchorWidthMeters
        mappingVisualAnchorLabel = visualAnchorLabel
        mappingVisualAnchorEnabled = true
        resetMappingVisualSamples()

        return startSession()
    }

    fun startNavigation(
        destination: String,
        points: List<RoutePoint>,
        startLabel: String = "Route start",
        anchorLocalized: Boolean = false,
        requireVerifiedOffline: Boolean = false,
        heightAware: Boolean = false,
        expectedPointCount: Int = points.size,
        visualAnchorPng: ByteArray? = null,
        visualAnchorWidthMeters: Float? = null,
        visualAnchorLabel: String? = null,
        visualAnchorRouteOffsetDegrees: Float? = null,
        routeScenes: List<Map<String, Any?>> = emptyList(),
        findScenes: List<Map<String, Any?>> = emptyList(),
        findChannel: MethodChannel? = null,
        offlineReferencePng: ByteArray? = null,
        offlineReferenceWidthMeters: Float? = null,
        offlineStartOffsetX: Float? = null,
        offlineStartOffsetY: Float? = null,
        offlineStartOffsetZ: Float? = null,
        offlineStartForwardX: Float? = null,
        offlineStartForwardY: Float? = null,
        offlineStartForwardZ: Float? = null,
        offlineExtraReferenceJson: String? = null,
    ): String {
        val finding = findScenes.isNotEmpty()
        if (finding && (!heightAware || !requireVerifiedOffline || findChannel == null ||
                routeScenes.isNotEmpty() || points.isNotEmpty())) return "INVALID_FIND_ME"
        if (!finding && points.size < 2) return "ROUTE_TOO_SHORT"
        if (points.size != expectedPointCount ||
            points.any { !it.rightMeters.isFinite() ||
                !it.forwardMeters.isFinite() || !it.upMeters.isFinite() }) {
            return "INVALID_3D_ROUTE_POINTS"
        }
        if (heightAware && !requireVerifiedOffline) {
            return "VERIFIED_3D_START_REQUIRED"
        }
        if (heightAware && points.map { it.floor }.toSet().size > 1 &&
            points.maxOf { it.upMeters } - points.minOf { it.upMeters } < 0.60f) {
            return "3D_HEIGHT_NOT_MEASURED"
        }

        navigationMode = true
        navigationHeightAware = heightAware
        navigationStartCameraLocalUp = null
        navigationRouteAnchorLocalY = null
        navigationVerifiedOfflineRequired = requireVerifiedOffline
        navigationDestination = destination
        navigationStartLabel = startLabel
        navigationAnchorLocalized = anchorLocalized
        navigationPoints = points
        navigationRouteWorldY = null
        navigationFloorTargetY = null
        navigationFloorVerified = false
        navigationOfflineRescanRequested = false
        navigationOfflineLastLockNanos = 0L
        navigationOfflineAnchorPausedSinceNanos = 0L
        navigationOfflineAutoRecoveryAttempts = 0
        navigationPreviousOfflineLockPose = null
        synchronized(navigationOfflineDiagnosticLines) {
            navigationOfflineDiagnosticLines.clear()
        }
        navigationOfflineTotalOutliers = 0
        navigationOfflineTotalHypothesisSwitches = 0
        navigationOfflineTotalReferenceLosses = 0
        navigationOfflineTotalAcceptedLocks = 0
        navigationOfflineTotalReferenceDisagreements = 0
        navigationOfflineLastAcceptedLockSummary = null
        navigationOfflineLastRelockComparison = null
        navigationOfflineLastDiagnosticReason = null
        navigationOfflineLastDiagnosticSampleNanos = 0L
        navigationOfflineLastProgressUpdateNanos = 0L
        logOfflineDiagnostic(
            "SESSION_START",
            "routeNodes=${points.size}; world XYZ are session-local. " +
                "Comparisons across app restarts need fixed scene references.",
        )

        val offlineReady = if (finding) {
            clearOfflineVisualStartConfiguration()
            val search = try {
                FindMe(findScenes, requireNotNull(findChannel))
            } catch (_: Exception) {
                return "INVALID_FIND_ME_SCENES"
            }
            findMe = search
            regularEntranceSearch = search.guide >= 0
            navigationScanner = search.scanner()
            navigationOfflineEnabled = true
            logOfflineDiagnostic(if (regularEntranceSearch) "ENTRANCES" else "FIND_ME_STARTED",
                "places=${search.places.size} guide=${search.guide}")
            true
        } else if (routeScenes.isNotEmpty()) {
            heightAware && requireVerifiedOffline && configureRouteScenes(routeScenes)
        } else configureOfflineVisualStart(
            png = offlineReferencePng,
            widthMeters = offlineReferenceWidthMeters,
            offsetX = offlineStartOffsetX,
            offsetY = offlineStartOffsetY,
            offsetZ = offlineStartOffsetZ,
            forwardX = offlineStartForwardX,
            forwardY = offlineStartForwardY,
            forwardZ = offlineStartForwardZ,
        )

        if ((requireVerifiedOffline || routeScenes.isNotEmpty()) && !offlineReady) {
            return "OFFLINE_REFERENCE_REQUIRED"
        }
        if (offlineReady) {
            if (!finding && routeScenes.isEmpty()) configureOfflineExtraReference(offlineExtraReferenceJson)
            clearVisualAnchorConfiguration()
            navigationStartMarkerBitmap?.recycle()
            navigationStartMarkerBitmap =
                visualAnchorPng?.let {
                    BitmapFactory.decodeByteArray(it, 0, it.size)
                }
            navigationStartMarkerBitmap?.let { qrPlacementRenderer.setBitmap(it) }
        } else {
            configureVisualAnchor(
                png = visualAnchorPng,
                widthMeters = visualAnchorWidthMeters,
                label = visualAnchorLabel,
                routeOffsetDegrees = visualAnchorRouteOffsetDegrees,
            )
        }
        navigationAligned = false
        alignmentRequested = false
        navigationQuickAlignRequested = false
        navigationManualResetRequested = false
        resetNavigationCalibration()
        resetNavigationContinuity()
        activeRouteIndex = 1
        navigationArrivalShown = false

        return startSession()
    }

    private fun startSession(): String {
        if (started) return "STARTED"

        try {
            val installStatus = ArCoreApk.getInstance().requestInstall(activity, true)
            if (installStatus == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                return "INSTALL_REQUESTED"
            }
        } catch (error: UnavailableDeviceNotCompatibleException) {
            return "UNSUPPORTED_DEVICE"
        } catch (error: UnavailableUserDeclinedInstallationException) {
            return "INSTALL_DECLINED"
        } catch (error: UnavailableArcoreNotInstalledException) {
            return "ARCORE_NOT_INSTALLED"
        } catch (error: UnavailableApkTooOldException) {
            return "ARCORE_APK_TOO_OLD"
        } catch (error: UnavailableSdkTooOldException) {
            return "SDK_TOO_OLD"
        } catch (error: Exception) {
            return "START_ERROR:${error.javaClass.simpleName}:${error.message ?: "unknown"}"
        }

        return try {
            val newSession = Session(activity)
            val config = Config(newSession).apply {
                focusMode = Config.FocusMode.AUTO
                updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                planeFindingMode =
                    if (navigationMode) {
                        Config.PlaneFindingMode.HORIZONTAL
                    } else {
                        Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                    }
                lightEstimationMode = Config.LightEstimationMode.DISABLED
            }
            configureVisualImageDatabase(newSession, config)
            // Registration may fail even when PNG bytes were present. Never
            // secretly fall back to an unverified manual start for 3D stairs.
            if (navigationMode && navigationVerifiedOfflineRequired &&
                !navigationOfflineEnabled) {
                newSession.close()
                return "OFFLINE_SCENE_REGISTRATION_FAILED"
            }
            newSession.configure(config)
            session = newSession

            val glView = GLSurfaceView(activity).apply {
                setEGLContextClientVersion(2)
                preserveEGLContextOnPause = true
                setRenderer(this@ArCoreTrackingEngine)
                renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            }

            if (navigationMode) {
                createNavigationOverlay(glView)
            } else if (mappingVisualAnchorEnabled) {
                createMappingVisualOverlay(glView)
            } else {
                val layoutParams = FrameLayout.LayoutParams(2, 2).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                }
                activity.addContentView(glView, layoutParams)
            }

            surfaceView = glView
            clearTrackingOrigin()
            clearNavigationFrame()
            latestCameraPose = null
            cameraTextureId = 0
            lastEmitNanos = 0L
            lastHudNanos = 0L
            lastCameraTrackingState = null
            lastCameraTrackingReason = null
            started = true

            resume()
            "STARTED"
        } catch (error: UnavailableDeviceNotCompatibleException) {
            cleanupFailedStart()
            "UNSUPPORTED_DEVICE"
        } catch (error: UnavailableArcoreNotInstalledException) {
            cleanupFailedStart()
            "ARCORE_NOT_INSTALLED"
        } catch (error: UnavailableApkTooOldException) {
            cleanupFailedStart()
            "ARCORE_APK_TOO_OLD"
        } catch (error: UnavailableSdkTooOldException) {
            cleanupFailedStart()
            "SDK_TOO_OLD"
        } catch (error: Exception) {
            cleanupFailedStart()
            "START_ERROR:${error.javaClass.simpleName}:${error.message ?: "unknown"}"
        }
    }

    /**
     * V10 live 3D trace, *not* cross-session navigation.
     * Shows the actual measured height profile in the world frame still
     * running from mapping, without stopping ARCore or inventing an alignment.
     */
    fun beginContinuous3DPreview(
        points: List<Continuous3DTracePoint>,
    ): String {
        if (!started || !sessionResumed || navigationMode || qrPlacementMode ||
            trackingOriginPosition == null) {
            return "NO_ACTIVE_MAPPING_FRAME"
        }
        if (continuous3DPreviewEnabled) return "PREVIEW_ALREADY_OPEN"
        if (points.size < 2 || points.size > 1500 ||
            points.any { !it.rightMeters.isFinite() ||
                !it.forwardMeters.isFinite() || !it.upMeters.isFinite() }) {
            return "INVALID_3D_TRACE"
        }
        continuous3DPreviewPoints = points.toList()
        continuous3DPreviewEnabled = true
        mainHandler.post {
            if (!continuous3DPreviewEnabled || !started) return@post
            // During mapping the GLSurfaceView is intentionally 2x2px:
            // expand the SAME view rather than recreating the EGL/ARCore
            // session and losing its unshared world frame.
            surfaceView?.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )

            val overlay = FrameLayout(activity)
            val status = TextView(activity).apply {
                text = "V10 • LIVE 3D ROUTE REVIEW\\n" +
                    "${points.size} measured XYZ points • renderer active\\n" +
                    "Point back along the route to inspect its vertical climb. " +
                    "This is a trace review, not re-localized navigation."
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = roundedBackground(0xC9091728.toInt(), dp(16).toFloat())
            }
            continuous3DPreviewStatus = status
            overlay.addView(
                status,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    gravity = Gravity.TOP
                    setMargins(dp(18), dp(45), dp(18), 0)
                },
            )

            val close = Button(activity).apply {
                text = "BACK TO MAPPER — KEEP SESSION"
                textSize = 13f
                setTextColor(Color.BLACK)
                background = roundedBackground(0xFF3DDC97.toInt(), dp(18).toFloat())
                setOnClickListener { endContinuous3DPreview() }
            }
            overlay.addView(
                close,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, dp(60),
                ).apply {
                    gravity = Gravity.BOTTOM
                    setMargins(dp(24), 0, dp(24), dp(42))
                },
            )
            continuous3DPreviewOverlay = overlay
            activity.addContentView(
                overlay,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        return "PREVIEW_STARTED"
    }

    fun endContinuous3DPreview() {
        continuous3DPreviewEnabled = false
        continuous3DPreviewPoints = emptyList()
        val overlay = continuous3DPreviewOverlay
        continuous3DPreviewOverlay = null
        continuous3DPreviewStatus = null
        mainHandler.post {
            (overlay?.parent as? ViewGroup)?.removeView(overlay)
            // Restore the tiny off-screen ARCore camera so the Flutter mapper
            // stays visible, preserving the same native Session and origin.
            if (started && !navigationMode) {
                surfaceView?.layoutParams = FrameLayout.LayoutParams(
                    2, 2,
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                }
            }
        }
    }

    private fun continuous3DWorldPoints(): List<FloatArray> {
        val origin = trackingOriginPosition ?: return emptyList()
        val points = continuous3DPreviewPoints
        // A fixed 1.1m camera-to-path display offset places the ribbon near
        // walking height. The RECORDED elevation difference is preserved
        // exactly; we do NOT convert points into one shared flat floor.
        return points.map { point ->
            floatArrayOf(
                origin[0] +
                    trackingRightX * point.rightMeters +
                    trackingForwardX * point.forwardMeters,
                origin[1] + point.upMeters - 1.10f,
                origin[2] +
                    trackingRightZ * point.rightMeters +
                    trackingForwardZ * point.forwardMeters,
            )
        }
    }

    fun resetOrigin() {
        clearTrackingOrigin()
        if (navigationMode) {
            clearNavigationFrame()
            navigationAligned = false
        }
        emitStatus("RESETTING_ORIGIN")
    }

    fun beginVisualQrPlacement(
        qrPng: ByteArray,
        widthMeters: Float,
        preserveMappingFrame: Boolean = false,
        onComplete: (Map<String, Any>?) -> Unit,
    ): String? {
        if (!started || session == null || surfaceView == null) {
            return "ARCore spatial mapping is not running."
        }
        if (navigationMode) {
            return "QR placement is only available while mapping."
        }
        if (qrPlacementMode) {
            return "Virtual QR camera is already open."
        }
        if (!sessionResumed) {
            return "ARCore camera is paused. Return to the mapper and retry."
        }
        if (continuous3DPreviewEnabled) {
            return "Close the 3D preview before placing a checkpoint."
        }
        if (trackingOriginPosition == null) {
            return "Mapping origin is not ready yet. Wait for TRACKING, then try again."
        }

        val bitmap = if (qrPng.isEmpty()) null else BitmapFactory.decodeByteArray(qrPng, 0, qrPng.size)
        if (bitmap == null && !preserveMappingFrame) return "The QR preview image could not be decoded."
        if (widthMeters <= 0f) {
            bitmap?.recycle()
            return "QR width must be positive."
        }

        qrPlacementBitmap?.recycle()
        qrPlacementBitmap = bitmap
        qrPlacementWidthMeters = widthMeters
        qrPlacementPreserveFrame = preserveMappingFrame
        qrPlacementDistanceMeters = 1.0f
        // Preserve the original placement defaults for existing callers.
        // The continuous mapper uses scene-first capture instead of the
        // manual floating/distance controls (which are hidden in that mode).
        qrPlacementSnapToSurface = !preserveMappingFrame
        qrPlacementCompletion = onComplete
        qrPlacementRequested = false
        qrPlacementTrackingReady = false
        qrPlacementReadinessMessage = null
        qrPlacementLocked = false
        qrPlacementLockedPayload = null
        offlineReferenceCaptureRequested = false
        offlineCaptureDeadlineMs = 0L
        offlineCaptureLastAttemptMs = 0L
        offlineReferenceCaptured = false
        offlineExtraCaptureRequested = false
        offlineExtraReferenceCaptured = false
        sceneMarkerPose = null
        placementScanner = if (preserveMappingFrame) EntranceScanner() else null
        qrPlacementMode = true
        qrPlacementRenderer.setBitmap(bitmap)

        mainHandler.post {
            try {
                if (!qrPlacementMode || !started || surfaceView == null) {
                    finishQrPlacement(
                        null,
                        "The ARCore session closed while opening the QR camera.",
                    )
                } else {
                    createQrPlacementOverlay()
                }
            } catch (error: Exception) {
                finishQrPlacement(
                    null,
                    "Virtual QR camera overlay failed: " +
                        error.javaClass.simpleName + " " +
                        (error.message ?: ""),
                )
            }
        }
        return null
    }

    private fun createQrPlacementOverlay() {
        val glView = surfaceView ?: run {
            finishQrPlacement(null)
            return
        }

        (qrPlacementOverlay?.parent as? ViewGroup)?.removeView(qrPlacementOverlay)

        glView.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        glView.bringToFront()

        val overlay = FrameLayout(activity)

        val status = TextView(activity).apply {
            text = if (qrPlacementPreserveFrame) {
                "Keep the entrance and nearby details in view. " +
                    "Slide your phone sideways, then back."
            } else {
                "PLACE QR ON A SURFACE\nMove slowly and aim at a detailed wall " +
                    "or floor. Place the QR when its preview appears."
            }
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = roundedBackground(0xC0000000.toInt(), dp(18).toFloat())
        }
        qrPlacementStatusText = status
        overlay.addView(
            status,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.TOP
                setMargins(dp(20), dp(36), dp(20), 0)
            },
        )

        if (qrPlacementPreserveFrame) {
            val aim = TextView(activity).apply {
                text = "+"
                textSize = 36f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setShadowLayer(3f, 0f, 0f, Color.BLACK)
            }
            qrPlacementAimView = aim
            overlay.addView(aim, FrameLayout.LayoutParams(dp(56), dp(56)).apply {
                gravity = Gravity.CENTER
            })
        }
        val distanceRow = LinearLayout(activity).apply {
            visibility = if (qrPlacementPreserveFrame || qrPlacementSnapToSurface) View.GONE else View.VISIBLE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedBackground(0xB8000000.toInt(), dp(22).toFloat())
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }

        val nearer = Button(activity).apply {
            text = "−"
            textSize = 22f
            setTextColor(Color.WHITE)
            background = roundedBackground(0x33000000, dp(18).toFloat())
            setOnClickListener { adjustQrPlacementDistance(-0.20f) }
        }
        val distance = TextView(activity).apply {
            text = "1.0 m"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        qrPlacementDistanceText = distance
        val farther = Button(activity).apply {
            text = "+"
            textSize = 20f
            setTextColor(Color.WHITE)
            background = roundedBackground(0x33000000, dp(18).toFloat())
            setOnClickListener { adjustQrPlacementDistance(0.20f) }
        }

        qrPlacementDistanceRow = distanceRow
        distanceRow.addView(
            nearer,
            LinearLayout.LayoutParams(dp(58), dp(48)),
        )
        distanceRow.addView(
            distance,
            LinearLayout.LayoutParams(dp(110), dp(48)),
        )
        distanceRow.addView(
            farther,
            LinearLayout.LayoutParams(dp(58), dp(48)),
        )

        overlay.addView(
            distanceRow,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(56),
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
                bottomMargin = dp(118)
            },
        )

        val snap = Button(activity).apply {
            visibility = if (qrPlacementPreserveFrame) View.GONE else View.VISIBLE
            text = if (qrPlacementSnapToSurface) "SNAP TO SURFACE: ON"
                else "SNAP TO SURFACE: OFF"
            textSize = 13f
            setTextColor(Color.WHITE)
            background = roundedBackground(0xCC263E63.toInt(), dp(20).toFloat())
            setOnClickListener {
                if (qrPlacementLocked) return@setOnClickListener
                qrPlacementSnapToSurface = !qrPlacementSnapToSurface
                qrPlacementReadinessMessage = null
                qrPlacementRequested = false
                qrPlacementButton?.isEnabled = false
                text = if (qrPlacementSnapToSurface) {
                    "SNAP TO SURFACE: ON"
                } else {
                    "SNAP TO SURFACE: OFF"
                }
                qrPlacementDistanceRow?.visibility =
                    if (qrPlacementSnapToSurface) View.GONE else View.VISIBLE
                qrPlacementStatusText?.text =
                    if (qrPlacementSnapToSurface) {
                        "SURFACE SNAP ON — aim the CENTER at a tracked tile, " +
                            "floor or wall point. ARCore fixes actual depth. " +
                            "Tap PLACE QR HERE when the preview appears."
                    } else {
                        "FREE FLOATING — position the QR in 3D with the " +
                            "distance buttons; surface recognition is optional."
                    }
            }
        }
        qrPlacementSnapButton = snap
        overlay.addView(
            snap,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(48),
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(dp(24), 0, dp(24), dp(184))
            },
        )

        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val place = Button(activity).apply {
            isEnabled = false
            text = if (qrPlacementPreserveFrame) "SCANNING…" else "PLACE QR HERE"
            textSize = 15f
            setTextColor(Color.BLACK)
            background = roundedBackground(0xFF3DDC97.toInt(), dp(24).toFloat())
            setOnClickListener {
                when {
                    qrPlacementLocked && offlineReferenceCaptured -> {
                        if (!offlineExtraCaptureRequested) {
                            finishQrPlacement(qrPlacementLockedPayload)
                        }
                    }
                    qrPlacementPreserveFrame -> return@setOnClickListener
                    qrPlacementLocked -> {
                        if (offlineReferenceCaptureRequested) return@setOnClickListener
                        offlineCaptureDeadlineMs = SystemClock.elapsedRealtime() + 5000L
                        offlineReferenceCaptureRequested = true
                        isEnabled = false
                        text = "SCANNING…"
                        qrPlacementStatusText?.text =
                            "Aim at a fixed sign or door near the center. " +
                                "Move slowly sideways; we will save a measured view automatically."
                    }
                    else -> {
                        qrPlacementRequested = true
                        qrPlacementStatusText?.text = "Locking the virtual QR pose without " +
                            "resetting your recorded route..."
                    }
                }
            }
        }
        qrPlacementButton = place

        // Optional extra scene patch for V2: a second doorway/sign/texture
        // gives the resolver an alternative real-world view to recognize.
        val extra = Button(activity).apply {
            text = "OPTIONAL: SAVE 2ND VIEW"
            textSize = 13f
            setTextColor(Color.WHITE)
            background = roundedBackground(0xCC263E63.toInt(), dp(20).toFloat())
            visibility = android.view.View.GONE
            setOnClickListener {
                if (qrPlacementLocked && offlineReferenceCaptured &&
                    !offlineExtraReferenceCaptured
                ) {
                    offlineExtraCaptureRequested = true
                    isEnabled = false
                    qrPlacementButton?.isEnabled = false
                    qrPlacementStatusText?.text =
                        "Aim at a DIFFERENT detailed flat surface close to the start. " +
                            "Saving the second offline reference..."
                }
            }
        }
        qrPlacementExtraButton = extra
        overlay.addView(
            extra,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(48),
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(dp(24), 0, dp(24), dp(108))
            },
        )

        if (qrPlacementPreserveFrame && qrPlacementBitmap != null) {
            addSceneQrToggle(overlay, Gravity.BOTTOM or Gravity.START, 108)
        }
        val cancel = Button(activity).apply {
            text = "CANCEL"
            textSize = 14f
            setTextColor(Color.WHITE)
            background = roundedBackground(0xC0000000.toInt(), dp(24).toFloat())
            setOnClickListener { finishQrPlacement(null) }
        }

        controls.addView(
            place,
            LinearLayout.LayoutParams(0, dp(58), 2f).apply {
                marginEnd = dp(10)
            },
        )
        controls.addView(
            cancel,
            LinearLayout.LayoutParams(0, dp(58), 1f),
        )

        overlay.addView(
            controls,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(58),
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(dp(24), 0, dp(24), dp(42))
            },
        )

        activity.addContentView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        qrPlacementOverlay = overlay
        // The GL thread may have reported readiness before these controls existed.
        qrPlacementReadinessMessage = null
    }

    private fun adjustQrPlacementDistance(deltaMeters: Float) {
        qrPlacementDistanceMeters =
            (qrPlacementDistanceMeters + deltaMeters).coerceIn(0.40f, 3.00f)
        qrPlacementDistanceText?.text =
            String.format(java.util.Locale.US, "%.1f m", qrPlacementDistanceMeters)
    }

    private fun handleQrPlacementFrame(
        frame: Frame,
        currentPose: Pose,
        camera: com.google.ar.core.Camera,
    ) {
        if (qrPlacementPreserveFrame && !qrPlacementLocked) {
            if (placementScanner == null) placementScanner = EntranceScanner()
            handleSceneFirstEntrance(frame, currentPose)
            return
        }
        if (qrPlacementLocked) {
            val anchorReady = (if (qrPlacementPreserveFrame) qrCheckpointWorldAnchor
                else mappingStartWorldAnchor)?.trackingState == TrackingState.TRACKING
            if (qrPlacementTrackingReady != anchorReady) {
                setQrPlacementTrackingReady(anchorReady)
            }
            if (!anchorReady) return
            if (!qrPlacementPreserveFrame || (showSceneQr && qrPlacementBitmap != null)) {
                drawLockedMappingStartQr(camera)
            }
            if (qrPlacementPreserveFrame) return

            if (offlineExtraCaptureRequested && offlineReferenceCaptured) {
                offlineExtraCaptureRequested = false
                val capture = captureOfflineStartReference(
                    frame = frame,
                    currentPose = currentPose,
                )
                if (capture.first != null) {
                    // JSON is easy to serialize in the venue package, and
                    // remains optional for routes authored by the V1 mapper.
                    val extraJson = JSONObject()
                    val values = capture.first!!.payload
                    val pngBytes = values["offline_reference_png"] as ByteArray
                    extraJson.put(
                        "png_b64",
                        Base64.encodeToString(pngBytes, Base64.NO_WRAP),
                    )
                    for (key in listOf(
                        "offline_reference_width_m",
                        "offline_start_offset_x",
                        "offline_start_offset_y",
                        "offline_start_offset_z",
                        "offline_start_forward_x",
                        "offline_start_forward_y",
                        "offline_start_forward_z",
                    )) {
                        extraJson.put(key, values[key])
                    }
                    qrPlacementLockedPayload =
                        (qrPlacementLockedPayload ?: emptyMap()) +
                            mapOf("offline_extra_reference_json" to extraJson.toString())
                    offlineExtraReferenceCaptured = true
                }
                mainHandler.post {
                    qrPlacementButton?.isEnabled = true
                    qrPlacementExtraButton?.apply {
                        isEnabled = true
                        if (offlineExtraReferenceCaptured) {
                            text = "2ND VIEW SAVED"
                            visibility = android.view.View.GONE
                            qrPlacementStatusText?.text =
                                "TWO START VIEWS SAVED — you can start recording. " +
                                    "Either detailed area can restore this entrance offline."
                        } else {
                            qrPlacementStatusText?.text =
                                capture.second ?: "Second view not recognized; try again."
                            text = "RETRY 2ND VIEW"
                        }
                    }
                }
            }

            if (offlineReferenceCaptureRequested) {
                val now = SystemClock.elapsedRealtime()
                if (now - offlineCaptureLastAttemptMs < 400L) return
                offlineCaptureLastAttemptMs = now
                val capture = captureOfflineStartReference(
                    frame = frame,
                    currentPose = currentPose,
                )
                if (!qrPlacementMode) return
                if (capture.first == null && now < offlineCaptureDeadlineMs) {
                    mainHandler.post {
                        if (qrPlacementMode && offlineReferenceCaptureRequested) {
                            qrPlacementButton?.isEnabled = false
                            qrPlacementStatusText?.text = capture.second ?: "Scanning the start area…"
                        }
                    }
                    return
                }
                offlineReferenceCaptureRequested = false
                mainHandler.post {
                    if (!qrPlacementMode) return@post
                    val button = qrPlacementButton
                    button?.isEnabled = true
                    if (capture.first != null) {
                        qrPlacementLockedPayload =
                            (qrPlacementLockedPayload ?: emptyMap()) + capture.first!!.payload
                        offlineReferenceCaptured = true
                        qrPlacementStatusText?.text =
                            "Start area saved. Tap START RECORDING."
                        button?.text = "START RECORDING"
                        qrPlacementExtraButton?.visibility =
                            android.view.View.VISIBLE
                    } else {
                        qrPlacementStatusText?.text =
                            capture.second ?: "Could not capture start area. Try again."
                        button?.text = "RETRY START AREA"
                    }
                }
            }
            return
        }

        val cameraForward = currentPose.getTransformedAxis(2, -1f)
        val cameraPosition = currentPose.translation
        val distance = qrPlacementDistanceMeters

        val center = floatArrayOf(
            cameraPosition[0] + cameraForward[0] * distance,
            cameraPosition[1] + cameraForward[1] * distance,
            cameraPosition[2] + cameraForward[2] * distance,
        )

        var snappedWallNormal: FloatArray? = null
        var placementPlane: Plane? = null
        // Use one mode for the entire frame, including anchor creation.
        val snapToSurface = qrPlacementSnapToSurface
        if (snapToSurface) {
            val view = surfaceView ?: return
            val hit = findPlaneHit(
                frame = frame,
                x = view.width * 0.5f,
                y = view.height * 0.5f,
                requiredPlane = null,
            )
            val plane = hit?.trackable as? Plane
            if (hit == null || plane == null ||
                plane.type == Plane.Type.HORIZONTAL_DOWNWARD_FACING
            ) {
                qrPlacementRequested = false
                setQrPlacementTrackingReady(
                    false,
                    "FINDING SURFACE — move slowly and aim at a detailed wall " +
                        "or floor. Wait for the QR preview before placing it.",
                )
                return
            }
            placementPlane = plane

            val point = hit.hitPose.translation
            center[0] = point[0]
            center[1] = point[1]
            center[2] = point[2]
            if (plane.type == Plane.Type.HORIZONTAL_UPWARD_FACING) {
                // Keep the upright start portal visibly ABOVE the tile,
                // not half buried in the floor.
                center[1] += qrPlacementWidthMeters * 0.5f + 0.02f
            } else if (plane.type == Plane.Type.VERTICAL) {
                // Avoid depth fighting with the real wall surface.
                val normal = plane.centerPose.getTransformedAxis(1, 1f)
                val towardCamera = floatArrayOf(
                    cameraPosition[0] - center[0],
                    cameraPosition[1] - center[1],
                    cameraPosition[2] - center[2],
                )
                val sign = if (dotVector(normal, towardCamera) >= 0f) 1f else -1f
                val horizontalLength = sqrt(
                    normal[0] * normal[0] + normal[2] * normal[2],
                )
                if (horizontalLength > 0.1f) {
                    snappedWallNormal = floatArrayOf(
                        normal[0] * sign / horizontalLength,
                        0f,
                        normal[2] * sign / horizontalLength,
                    )
                }
                center[0] += normal[0] * sign * 0.02f
                center[1] += normal[1] * sign * 0.02f
                center[2] += normal[2] * sign * 0.02f
            }
        }

        // Keep the QR upright regardless of phone pitch/roll. Its outward
        // normal faces back toward the user at placement time.
        val horizontal = horizontalForward(currentPose)
        // Surface-snapped wall QRs face the actual wall normal, not whatever
        // oblique viewing direction the phone happened to have at placement.
        val outwardX = snappedWallNormal?.get(0) ?: -horizontal[0]
        val outwardZ = snappedWallNormal?.get(2) ?: -horizontal[2]
        val rightAxis = floatArrayOf(outwardZ, 0f, -outwardX)
        val upAxis = floatArrayOf(0f, 1f, 0f)

        qrPlacementRenderer.draw(
            camera = camera,
            center = center,
            rightAxis = rightAxis,
            upAxis = upAxis,
            sizeMeters = qrPlacementWidthMeters,
        )

        setQrPlacementTrackingReady(
            true,
            if (snapToSurface) {
                "SURFACE FOUND — tap PLACE QR HERE to attach the QR here."
            } else {
                "FLOATING QR — adjust distance, then tap PLACE QR HERE."
            },
        )

        if (!qrPlacementRequested) return
        qrPlacementRequested = false

        val activeSession = session ?: run {
            mainHandler.post {
                qrPlacementStatusText?.text =
                    "ARCore session is unavailable. Cancel and restart mapping."
            }
            return
        }

        val anchorPose = horizontalPoseFromForward(
            position = center,
            forwardX = outwardX,
            forwardZ = outwardZ,
        )

        // A plane-attached anchor follows refinements to that physical surface.
        // Keep the preview's upright orientation and offset in the anchor pose.
        val newAnchor = try {
            placementPlane?.createAnchor(anchorPose)
                ?: activeSession.createAnchor(anchorPose)
        } catch (_: com.google.ar.core.exceptions.NotTrackingException) {
            setQrPlacementTrackingReady(false)
            return
        }
        // The older dedicated start-marker workflow intentionally
        // creates a fresh local mapping origin.
        releaseMappingStartAnchor()
        mappingStartWorldAnchor = newAnchor
        mappingStartQrVisible = true
        mappingStartQrWidthMeters = qrPlacementWidthMeters
        trackingOriginPosition = anchorPose.translation.copyOf()
        trackingForwardX = outwardX
        trackingForwardZ = outwardZ
        trackingRightX = -trackingForwardZ
        trackingRightZ = trackingForwardX
        qrPlacementLockedPayload = mapOf(
            "right_m" to 0.0,
            "forward_m" to 0.0,
            "up_m" to 0.0,
            "facing_deg" to 0.0,
        )
        qrPlacementLocked = true

        mainHandler.post {
            qrPlacementStatusText?.text =
                "START LOCKED — the QR is fixed. " +
                    "Aim at a fixed sign or detailed door (not a movable object), " +
                    "then tap SAVE START AREA. The virtual QR can stay where it is."
            qrPlacementButton?.text = "SAVE START AREA"
            qrPlacementDistanceRow?.visibility = android.view.View.GONE
            qrPlacementSnapButton?.visibility = android.view.View.GONE
        }
    }

    private fun addSceneQrToggle(overlay: FrameLayout, gravity: Int, margin: Int) {
        overlay.addView(android.widget.CheckBox(activity).apply {
            text = "Show virtual QR"
            setTextColor(Color.WHITE)
            setBackgroundColor(0xB8000000.toInt())
            setPadding(dp(4), dp(4), dp(10), dp(4))
            isChecked = showSceneQr
            setOnCheckedChangeListener { _, checked -> showSceneQr = checked }
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, dp(44),
        ).apply {
            this.gravity = gravity
            setMargins(dp(24), dp(margin), dp(24), dp(margin))
        })
    }

    private fun handleSceneFirstEntrance(frame: Frame, currentPose: Pose) {
        val scanner = placementScanner ?: return
        val completion = qrPlacementCompletion ?: return
        val view = surfaceView ?: return
        if (view.width < 100 || view.height < 100 || trackingOriginPosition == null) return
        val result = try {
            scanner.poll(frame, view.height.toFloat() / view.width)
        } catch (error: Exception) {
            Log.e("Entrance", "Could not scan this view", error)
            setQrPlacementTrackingReady(false, "Camera scan unavailable. Cancel and reopen the entrance.")
            return
        } ?: return
        if (scanner !== placementScanner || !qrPlacementMode) return
        val marker = result.marker
        if (marker == null) {
            setQrPlacementTrackingReady(false, result.hint)
            return
        }
        // Link the route to the camera that supplied the verified image.
        if (vectorDistance(currentPose.translation, result.camera.translation) > .35f) return
        val cameraLocal = trackingLocalPosition(result.camera)
        val payload = mapOf(
            "offline_scene" to (result.bytes ?: return),
            "offline_reference_png" to (result.preview ?: return),
            "capture_camera_right_m" to cameraLocal.right.toDouble(),
            "capture_camera_forward_m" to cameraLocal.forward.toDouble(),
            "capture_camera_up_m" to cameraLocal.up.toDouble(),
            "capture_camera_timestamp_ms" to result.time / 1_000_000L,
        )
        val pose = SceneTransforms.marker(marker)
        val newAnchor = try {
            session?.createAnchor(pose)
        } catch (_: Exception) {
            null
        } ?: return
        synchronized(this) {
            if (!qrPlacementMode || qrPlacementCompletion !== completion || placementScanner !== scanner) {
                newAnchor.detach()
                return
            }
            qrCheckpointWorldAnchor?.detach()
            qrCheckpointWorldAnchor = newAnchor
            placementScanner = null
            sceneMarkerPose = pose
            qrPlacementLockedPayload = payload
            offlineReferenceCaptured = true
            qrPlacementTrackingReady = false
            qrPlacementLocked = true
        }
        mainHandler.post {
            if (!qrPlacementMode || qrPlacementCompletion !== completion) return@post
            qrPlacementAimView?.visibility = View.GONE
            qrPlacementButton?.text = "SAVE ENTRANCE"
            qrPlacementStatusText?.text = "View recognized. Waiting for tracking…"
        }
    }

    // The dedicated legacy mapper still records a measured image patch.
    private data class OfflineReferenceCapture(
        val payload: Map<String, Any>,
    )

    private fun captureOfflineStartReference(
        frame: Frame,
        currentPose: Pose,
    ): Pair<OfflineReferenceCapture?, String?> {
        val view = surfaceView
            ?: return Pair(null, "AR view is not ready. Try again.")
        val startAnchor = mappingStartWorldAnchor
        if (startAnchor == null) {
            return Pair(null, "Visual checkpoint anchor is missing. Try again.")
        }

        if (view.width < 100 || view.height < 100) {
            return Pair(null, "AR view is still sizing. Hold steady and retry.")
        }

        val centerX = view.width * 0.5f
        val centerY = view.height * 0.5f
        val offset = minOf(view.width, view.height) * 0.18f
        // Search the central region, not just one exact ray. Each candidate
        // still needs a real measured patch and a usable recognition image.
        val candidates = listOf(
            centerX to centerY,
            (centerX - offset) to centerY,
            (centerX + offset) to centerY,
            centerX to (centerY - offset),
            centerX to (centerY + offset),
        )
        var bestError: String? = null
        for ((x, y) in candidates) {
            val result = captureMeasuredReferenceAt(
                frame, currentPose, view, startAnchor, x, y,
            )
            if (result.first != null) return result
            if (bestError == null || bestError.startsWith("NO TRACKED SURFACE")) {
                bestError = result.second
            }
        }
        return Pair(null, bestError ?: "No usable fixed surface. Try a detailed door or sign.")
    }

    private fun captureMeasuredReferenceAt(
        frame: Frame,
        currentPose: Pose,
        view: GLSurfaceView,
        startAnchor: Anchor,
        centerX: Float,
        centerY: Float,
    ): Pair<OfflineReferenceCapture?, String?> {
        val centerHit = findPlaneHit(frame, centerX, centerY, null)
            ?: return Pair(
                null,
                "NO TRACKED SURFACE — slowly move sideways toward a fixed " +
                    "sign or detailed door. A floating QR alone cannot restore this location.",
            )
        val plane = centerHit.trackable as Plane
        // Try smaller real, measured patches when ARCore has only mapped
        // part of a door or wall. Never synthesize a plane, width or depth.
        data class Patch(
            val half: Float,
            val left: FloatArray,
            val right: FloatArray,
            val top: FloatArray,
            val bottom: FloatArray,
            val width: Float,
            val height: Float,
        )
        var patch: Patch? = null
        for (fraction in listOf(0.23f, 0.18f, 0.14f, 0.10f)) {
            val h = minOf(view.width, view.height) * fraction
            val l = findPlaneHit(frame, centerX - h, centerY, plane) ?: continue
            val r = findPlaneHit(frame, centerX + h, centerY, plane) ?: continue
            val t = findPlaneHit(frame, centerX, centerY - h, plane) ?: continue
            val d = findPlaneHit(frame, centerX, centerY + h, plane) ?: continue
            // Ensure the whole image crop belongs to the same tracked plane.
            if (listOf(-1f to -1f, -1f to 1f, 1f to -1f, 1f to 1f).any {
                findPlaneHit(frame, centerX + it.first * h,
                    centerY + it.second * h, plane) == null
            }) continue
            val width = vectorDistance(l.hitPose.translation, r.hitPose.translation)
            val height = vectorDistance(t.hitPose.translation, d.hitPose.translation)
            if (width !in 0.15f..2.5f || height !in 0.15f..2.5f) continue
            patch = Patch(h, l.hitPose.translation, r.hitPose.translation,
                t.hitPose.translation, d.hitPose.translation, width, height)
            break
        }
        val measured = patch ?: return Pair(null,
            "NEED A LARGER TRACKED PATCH — aim at a distinctive flat sign or " +
                "door, move slightly sideways so ARCore can measure it, then retry.")
        val half = measured.half
        val left = measured.left
        val right = measured.right
        val top = measured.top
        val bottom = measured.bottom
        val referenceWidthMeters = measured.width
        val referenceHeightMeters = measured.height

        val xAxis = normalizeVector(
            floatArrayOf(
                right[0] - left[0],
                right[1] - left[1],
                right[2] - left[2],
            ),
        ) ?: return Pair(null, "Could not determine reference orientation.")

        val downRaw = floatArrayOf(
            bottom[0] - top[0],
            bottom[1] - top[1],
            bottom[2] - top[2],
        )
        val planeNormalRaw = plane.centerPose.getTransformedAxis(1, 1f)
        var yAxis = normalizeVector(planeNormalRaw)
            ?: return Pair(null, "Could not determine surface normal.")
        var zAxis = normalizeVector(crossVector(xAxis, yAxis))
            ?: return Pair(null, "Could not determine reference up/down axis.")

        val toCamera = normalizeVector(
            floatArrayOf(
                currentPose.tx() - centerHit.hitPose.tx(),
                currentPose.ty() - centerHit.hitPose.ty(),
                currentPose.tz() - centerHit.hitPose.tz(),
            ),
        )
        if (toCamera == null || abs(dotVector(yAxis, toCamera)) < 0.94f) {
            return Pair(
                null,
                "FACE THE SURFACE STRAIGHT ON — stand opposite the chosen " +
                    "wall/sign, not diagonally. The image needs a reliable measured scale.",
            )
        }

        // Pick the plane-normal sign whose +Z follows the captured image's
        // screen-down direction. This makes our saved basis match the bitmap
        // orientation ARCore will use when recognizing it later.
        if (dotVector(zAxis, downRaw) < 0f) {
            yAxis = floatArrayOf(-yAxis[0], -yAxis[1], -yAxis[2])
            zAxis = floatArrayOf(-zAxis[0], -zAxis[1], -zAxis[2])
        }

        val bitmap = try {
            captureReferenceBitmap(
                frame = frame,
                centerViewX = centerX / view.width.toFloat(),
                centerViewY = centerY / view.height.toFloat(),
                halfViewX = half / view.width.toFloat(),
                halfViewY = half / view.height.toFloat(),
                physicalAspect =
                    referenceHeightMeters / referenceWidthMeters,
            )
        } catch (_: NotYetAvailableException) {
            return Pair(
                null,
                "CAMERA FRAME NOT READY — hold still for a moment and retry.",
            )
        } catch (error: Exception) {
            return Pair(
                null,
                "Could not capture the entrance image: " +
                    error.javaClass.simpleName,
            )
        }

        val quality = referenceTextureScore(bitmap)
        if (quality < 7.0) {
            bitmap.recycle()
            return Pair(
                null,
                "NOT ENOUGH UNIQUE DETAIL — choose text, signs, or a unique " +
                    "doorframe/door poster. Avoid repeating mosaic tiles.",
            )
        }

        // Use the same feature registration algorithm that navigation will
        // use, without configuring or resetting the live mapping session.
        val activeSession = session
        if (activeSession == null) {
            bitmap.recycle()
            return Pair(null, "Camera session is unavailable.")
        }
        try {
            val validationDatabase = AugmentedImageDatabase(activeSession)
            validationDatabase.addImage("entrance_quality_check", bitmap, referenceWidthMeters)
        } catch (_: com.google.ar.core.exceptions.ImageInsufficientQualityException) {
            bitmap.recycle()
            return Pair(null, "ARCore cannot recognize enough detail. Try a sign with text or a logo.")
        } catch (_: Exception) {
            bitmap.recycle()
            return Pair(null, "Could not verify the image. Hold steady and try again.")
        }

        val png = ByteArrayOutputStream().use { stream ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            stream.toByteArray()
        }
        bitmap.recycle()

        val referenceCenter = centerHit.hitPose.translation
        val startPose = startAnchor.pose
        val startPosition = startPose.translation
        val startDelta = floatArrayOf(
            startPosition[0] - referenceCenter[0],
            startPosition[1] - referenceCenter[1],
            startPosition[2] - referenceCenter[2],
        )
        // ARCore can refine an Anchor's pose after the original placement.
        // Preserve the forward vector from the LIVE anchored pose, not the
        // initial trackingForwardX/Z snapshot captured when QR was placed.
        // Otherwise the visual-reference -> start transform can disagree
        // with the QR's actual stabilized orientation by several degrees.
        val startForwardWorld = startPose.getTransformedAxis(2, -1f)

        return Pair(
            OfflineReferenceCapture(mapOf(
                "offline_reference_png" to png,
                "offline_reference_width_m" to referenceWidthMeters.toDouble(),
                "offline_start_offset_x" to dotVector(startDelta, xAxis).toDouble(),
                "offline_start_offset_y" to dotVector(startDelta, yAxis).toDouble(),
                "offline_start_offset_z" to dotVector(startDelta, zAxis).toDouble(),
                "offline_start_forward_x" to
                    dotVector(startForwardWorld, xAxis).toDouble(),
                "offline_start_forward_y" to
                    dotVector(startForwardWorld, yAxis).toDouble(),
                "offline_start_forward_z" to
                    dotVector(startForwardWorld, zAxis).toDouble(),
                "offline_reference_quality" to quality,
            )),
            null,
        )
    }

    private fun findPlaneHit(
        frame: Frame,
        x: Float,
        y: Float,
        requiredPlane: Plane?,
    ): com.google.ar.core.HitResult? {
        for (hit in frame.hitTest(x, y)) {
            val plane = hit.trackable as? Plane ?: continue
            if (requiredPlane != null && plane != requiredPlane) continue
            if (plane.trackingState != TrackingState.TRACKING) continue
            if (!plane.isPoseInPolygon(hit.hitPose)) continue
            return hit
        }
        return null
    }

    @Throws(NotYetAvailableException::class)
    private fun captureReferenceBitmap(
        frame: Frame,
        centerViewX: Float,
        centerViewY: Float,
        halfViewX: Float,
        halfViewY: Float,
        physicalAspect: Float,
    ): Bitmap {
        val image = frame.acquireCameraImage()
        try {
            val outputWidth = 384
            val outputHeight = (outputWidth * physicalAspect)
                .toInt()
                .coerceIn(240, 640)
            val inputCoords = ByteBuffer
                .allocateDirect(8 * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                put(
                    floatArrayOf(
                        centerViewX - halfViewX, centerViewY - halfViewY,
                        centerViewX + halfViewX, centerViewY - halfViewY,
                        centerViewX + halfViewX, centerViewY + halfViewY,
                        centerViewX - halfViewX, centerViewY + halfViewY,
                    ),
                )
                rewind()
            }
            val imageCoords = ByteBuffer
                .allocateDirect(8 * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            frame.transformCoordinates2d(
                Coordinates2d.VIEW_NORMALIZED,
                inputCoords,
                Coordinates2d.IMAGE_PIXELS,
                imageCoords,
            )
            imageCoords.rewind()
            val corners = FloatArray(8)
            imageCoords.get(corners)

            val yPlane = image.planes[0]
            val buffer = yPlane.buffer.duplicate()
            val rowStride = yPlane.rowStride
            val pixelStride = yPlane.pixelStride
            val pixels = IntArray(outputWidth * outputHeight)

            for (oy in 0 until outputHeight) {
                val v = oy.toFloat() / (outputHeight - 1).toFloat()

                val leftX = lerp(corners[0], corners[6], v)
                val leftY = lerp(corners[1], corners[7], v)
                val rightX = lerp(corners[2], corners[4], v)
                val rightY = lerp(corners[3], corners[5], v)

                for (ox in 0 until outputWidth) {
                    val u = ox.toFloat() / (outputWidth - 1).toFloat()
                    val imageX = lerp(leftX, rightX, u)
                        .toInt()
                        .coerceIn(0, image.width - 1)
                    val imageY = lerp(leftY, rightY, u)
                        .toInt()
                        .coerceIn(0, image.height - 1)
                    val index = imageY * rowStride + imageX * pixelStride
                    val gray = buffer.get(index).toInt() and 0xFF
                    pixels[oy * outputWidth + ox] =
                        Color.argb(255, gray, gray, gray)
                }
            }

            return Bitmap.createBitmap(
                pixels,
                outputWidth,
                outputHeight,
                Bitmap.Config.ARGB_8888,
            )
        } finally {
            image.close()
        }
    }

    private fun referenceTextureScore(bitmap: Bitmap): Double {
        val width = bitmap.width
        val height = bitmap.height
        if (width < 8 || height < 8) return 0.0

        var total = 0.0
        var count = 0
        val step = 4
        for (y in 0 until height - step step step) {
            for (x in 0 until width - step step step) {
                val here = Color.red(bitmap.getPixel(x, y))
                val right = Color.red(bitmap.getPixel(x + step, y))
                val down = Color.red(bitmap.getPixel(x, y + step))
                total += abs(here - right) + abs(here - down)
                count += 2
            }
        }
        return if (count == 0) 0.0 else total / count.toDouble()
    }

    private fun vectorDistance(a: FloatArray, b: FloatArray): Float {
        val dx = a[0] - b[0]
        val dy = a[1] - b[1]
        val dz = a[2] - b[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun normalizeVector(value: FloatArray): FloatArray? {
        val length = sqrt(
            value[0] * value[0] +
                value[1] * value[1] +
                value[2] * value[2],
        )
        if (length < 1e-5f) return null
        return floatArrayOf(
            value[0] / length,
            value[1] / length,
            value[2] / length,
        )
    }

    private fun dotVector(a: FloatArray, b: FloatArray): Float =
        a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    private fun crossVector(a: FloatArray, b: FloatArray): FloatArray =
        floatArrayOf(
            a[1] * b[2] - a[2] * b[1],
            a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0],
        )

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun setQrPlacementTrackingReady(
        ready: Boolean,
        message: String = if (ready) {
            if (qrPlacementLocked && offlineReferenceCaptured)
                if (qrPlacementPreserveFrame) "View recognized. Save this entrance and its guide photo."
                else "Start ready. Tap START RECORDING."
            else "TRACKING RECOVERED — continue saving the start area."
        } else {
            "Tracking paused. Move slowly with fixed details in view."
        },
    ) {
        if (qrPlacementTrackingReady == ready && qrPlacementReadinessMessage == message) return
        qrPlacementTrackingReady = ready
        qrPlacementReadinessMessage = message

        mainHandler.post {
            if (!qrPlacementMode) return@post
            qrPlacementButton?.isEnabled = ready && !offlineReferenceCaptureRequested &&
                (!qrPlacementPreserveFrame || qrPlacementLocked)
            qrPlacementStatusText?.text = message
        }
    }

    private fun finalCheckpointPose(payload: Map<String, Any>?): Map<String, Any>? {
        if (payload == null || !qrPlacementPreserveFrame) return payload
        val anchor = qrCheckpointWorldAnchor ?: return null
        val origin = trackingOriginPosition ?: return null
        if (anchor.trackingState != TrackingState.TRACKING) return null

        // Keep the same marker frame used to encode the 3D points even if
        // ARCore has since refined the temporary preview anchor.
        val pose = sceneMarkerPose ?: anchor.pose
        val world = pose.translation
        val forward = pose.getTransformedAxis(2, -1f)
        val length = sqrt(forward[0] * forward[0] + forward[2] * forward[2])
        if (length < 0.1f) return null
        val right = (world[0] - origin[0]) * trackingRightX +
            (world[2] - origin[2]) * trackingRightZ
        val distanceForward = (world[0] - origin[0]) * trackingForwardX +
            (world[2] - origin[2]) * trackingForwardZ
        val facingRight = (forward[0] * trackingRightX +
            forward[2] * trackingRightZ) / length
        val facingForward = (forward[0] * trackingForwardX +
            forward[2] * trackingForwardZ) / length
        val facingDeg = atan2(facingRight, facingForward) *
            (180.0f / Math.PI.toFloat())
        return payload + mapOf(
            "right_m" to right.toDouble(),
            "forward_m" to distanceForward.toDouble(),
            "up_m" to (world[1] - origin[1]).toDouble(),
            "facing_deg" to facingDeg.toDouble(),
        )
    }

    @Synchronized private fun finishQrPlacement(
        payload: Map<String, Any>?,
        failure: String? = null,
    ) {
        if (!qrPlacementMode && qrPlacementCompletion == null) return

        val savedPayload = finalCheckpointPose(payload)
        if (payload != null && savedPayload == null && qrPlacementPreserveFrame) {
            setQrPlacementTrackingReady(false)
            return
        }
        val accepted = savedPayload != null
        qrPlacementMode = false
        qrPlacementRequested = false
        qrPlacementTrackingReady = false
        qrPlacementLocked = false
        qrPlacementLockedPayload = null
        placementScanner = null
        sceneMarkerPose = null
        offlineReferenceCaptureRequested = false
        offlineCaptureDeadlineMs = 0L
        offlineCaptureLastAttemptMs = 0L
        offlineReferenceCaptured = false
        offlineExtraCaptureRequested = false
        offlineExtraReferenceCaptured = false
        if (qrPlacementPreserveFrame) {
            qrCheckpointWorldAnchor?.detach()
            qrCheckpointWorldAnchor = null
        } else if (!accepted) {
            releaseMappingStartAnchor()
        }
        qrPlacementPreserveFrame = false
        val callback = qrPlacementCompletion
        qrPlacementCompletion = null

        mainHandler.post {
            val overlay = qrPlacementOverlay
            qrPlacementOverlay = null
            qrPlacementStatusText = null
            qrPlacementAimView = null
            qrPlacementDistanceText = null
            qrPlacementButton = null
            (overlay?.parent as? ViewGroup)?.removeView(overlay)

            surfaceView?.layoutParams = FrameLayout.LayoutParams(2, 2).apply {
                gravity = Gravity.BOTTOM or Gravity.END
            }

            if (!mappingStartQrVisible) {
                qrPlacementRenderer.setBitmap(null)
                qrPlacementBitmap?.recycle()
                qrPlacementBitmap = null
            }

            callback?.invoke(
                savedPayload ?: failure?.let { mapOf("placement_error" to it) },
            )
        }
    }

    private fun drawLockedMappingStartQr(
        camera: com.google.ar.core.Camera,
    ) {
        val anchor = (if (qrPlacementMode && qrPlacementPreserveFrame)
            qrCheckpointWorldAnchor else mappingStartWorldAnchor) ?: return
        if (anchor.trackingState != TrackingState.TRACKING) return

        val pose = anchor.pose
        val rightAxis = pose.getTransformedAxis(0, -1f)
        val upAxis = floatArrayOf(0f, 1f, 0f)

        qrPlacementRenderer.draw(
            camera = camera,
            center = pose.translation,
            rightAxis = rightAxis,
            upAxis = upAxis,
            sizeMeters = if (qrPlacementMode && qrPlacementPreserveFrame)
                qrPlacementWidthMeters else mappingStartQrWidthMeters,
        )
    }

    private fun releaseMappingStartAnchor() {
        try {
            mappingStartWorldAnchor?.detach()
        } catch (_: Exception) {
        }
        mappingStartWorldAnchor = null
        mappingStartQrVisible = false
    }

    fun pause() {
        if (!started) return
        surfaceView?.onPause()
        // A pending result from before backgrounding must never verify a
        // location after resume, even when the camera is already tracking.
        placementScanner = null
        navigationScanner?.let { navigationScanner = it.fresh() }
        if (sessionResumed) {
            session?.pause()
            sessionResumed = false
        }
    }

    fun resume() {
        if (!started) return
        try {
            if (!sessionResumed) {
                session?.resume()
                sessionResumed = true
            }
            surfaceView?.onResume()
        } catch (error: CameraNotAvailableException) {
            emitError("CAMERA_NOT_AVAILABLE", error.message)
        }
    }

    fun stop() {
        if (!started && session == null && surfaceView == null) return

        pause()

        navigationVerifiedOfflineRequired = false
        val oldOverlay = navigationOverlay
        val oldQrPlacementOverlay = qrPlacementOverlay
        val oldMappingVisualOverlay = mappingVisualOverlay
        val oldContinuous3DPreviewOverlay = continuous3DPreviewOverlay
        continuous3DPreviewEnabled = false
        continuous3DPreviewPoints = emptyList()
        continuous3DPreviewOverlay = null
        continuous3DPreviewStatus = null
        val pendingQrPlacement = qrPlacementCompletion
        val oldView = surfaceView
        navigationOverlay = null
        navigationStatusText = null
        navigationScanProgressBar = null
        navigationScanProgressLabel = null
        navigationScanDiagnosticsText = null
        navigationScanProgressCard = null
        navigationCopyDiagnosticsButton = null
        navigationArrowText = null
        navigationAlignButton = null
        navigationQuickAlignButton = null
        navigationReanchorButton = null
        navigationExitButton = null
        qrPlacementOverlay = null
        mappingVisualOverlay = null
        mappingVisualStatusText = null
        qrPlacementStatusText = null
        qrPlacementAimView = null
        qrPlacementDistanceText = null
        qrPlacementDistanceRow = null
        qrPlacementSnapButton = null
        qrPlacementSnapToSurface = true
        qrPlacementButton = null
        qrPlacementExtraButton = null
        qrPlacementCompletion = null
        qrPlacementMode = false
        qrPlacementPreserveFrame = false
        qrCheckpointWorldAnchor?.detach()
        qrCheckpointWorldAnchor = null
        qrPlacementRequested = false
        qrPlacementTrackingReady = false
        qrPlacementLocked = false
        qrPlacementLockedPayload = null
        placementScanner = null
        sceneMarkerPose = null
        offlineReferenceCaptureRequested = false
        offlineReferenceCaptured = false
        offlineExtraCaptureRequested = false
        offlineExtraReferenceCaptured = false
        releaseMappingStartAnchor()
        surfaceView = null

        val removeViews = Runnable {
            (oldOverlay?.parent as? ViewGroup)?.removeView(oldOverlay)
            (oldQrPlacementOverlay?.parent as? ViewGroup)?.removeView(oldQrPlacementOverlay)
            (oldMappingVisualOverlay?.parent as? ViewGroup)?.removeView(oldMappingVisualOverlay)
            (oldContinuous3DPreviewOverlay?.parent as? ViewGroup)
                ?.removeView(oldContinuous3DPreviewOverlay)
            if (oldOverlay == null && oldMappingVisualOverlay == null) {
                (oldView?.parent as? ViewGroup)?.removeView(oldView)
            }
            qrPlacementRenderer.setBitmap(null)
            qrPlacementBitmap?.recycle()
            qrPlacementBitmap = null
            pendingQrPlacement?.invoke(null)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeViews.run()
        } else {
            mainHandler.post(removeViews)
        }

        try {
            session?.close()
        } catch (_: Exception) {
        }

        session = null
        clearTrackingOrigin()
        clearNavigationFrame()
        navigationHeightAware = false
        latestCameraPose = null
        cameraTextureId = 0
        lastEmitNanos = 0L
        lastHudNanos = 0L
        started = false
        sessionResumed = false
        navigationMode = false
        navigationAligned = false
        alignmentRequested = false
        navigationQuickAlignRequested = false
        navigationManualResetRequested = false
        resetNavigationCalibration()
        resetNavigationContinuity()
        navigationArrivalShown = false
        navigationPoints = emptyList()
        clearVisualAnchorConfiguration()
        clearOfflineVisualStartConfiguration()
        navigationOfflineRescanRequested = false
        navigationStartMarkerBitmap?.recycle()
        navigationStartMarkerBitmap = null
        clearMappingVisualAnchorConfiguration()
        emitStatus("STOPPED")
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        cameraTextureId = textures[0]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE,
        )

        session?.setCameraTextureName(cameraTextureId)

        backgroundRenderer.createOnGlThread()
        qrPlacementRenderer.createOnGlThread()
        // V10 starts as mapping and opens the route review *later* without
        // recreating the EGL context. The breadcrumb program must exist
        // before beginContinuous3DPreview() can request any draw; otherwise
        // ArBreadcrumbRenderer.draw() returns silently (program == 0).
        breadcrumbRenderer.createOnGlThread()
    }

    @Suppress("DEPRECATION")
    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        session?.setDisplayGeometry(
            activity.windowManager.defaultDisplay.rotation,
            width,
            height,
        )
    }

    override fun onDrawFrame(gl: GL10?) {
        val activeSession = session ?: return
        if (!sessionResumed || cameraTextureId == 0) return

        try {
            val frame = activeSession.update()
            val camera = frame.camera

            if (
                navigationMode ||
                continuous3DPreviewEnabled ||
                qrPlacementMode ||
                mappingVisualAnchorEnabled ||
                mappingStartQrVisible
            ) {
                backgroundRenderer.draw(frame, cameraTextureId)
            }

            if (camera.trackingState != TrackingState.TRACKING) {
                val reason = camera.trackingFailureReason.name
                emitTrackingState(
                    state = camera.trackingState.name,
                    reason = reason,
                )
                if (qrPlacementMode) {
                    qrPlacementRequested = false
                    if (qrPlacementPreserveFrame && !qrPlacementLocked) placementScanner = null
                    setQrPlacementTrackingReady(false)
                }
                if (mappingVisualAnchorEnabled) {
                    setMappingVisualHud(
                        "TRACKING PAUSED — move slowly until ARCore recovers.",
                    )
                }
                if (navigationMode) {
                    if (!navigationTrackingLost) {
                        navigationTrackingLost = true
                        routeWindow?.reset()
                        navigationScanner?.let { navigationScanner = it.fresh() }
                        navigationTrackingLostAtNanos = frame.timestamp
                        if (navigationOfflineEnabled) {
                            logOfflineDiagnostic(
                                "CAMERA_TRACKING_PAUSED", "reason=$reason",
                            )
                        }
                    }
                    setNavigationArrowVisible(false)
                    setNavigationHud(
                        "TRACKING LOST — STOP WALKING\n" +
                            (
                                trackingFailureMessage(reason) ?:
                                    "Move the phone slowly until ARCore is tracking."
                            ),
                    )
                }
                return
            }

            val currentPose = camera.pose
            latestCameraPose = currentPose

            if (navigationMode && navigationOfflineRescanRequested) {
                navigationOfflineRescanRequested = false
                val target = requestedScene ?: selectedScene
                requestedScene = null
                if (target != null) beginSceneScan(target)
                logOfflineDiagnostic("RELOCK_STARTED",
                    "Existing route transform released; recomputing saved start.")
                releaseNavigationAnchor()
                navigationAligned = false
                navigationRouteWorldY = null
                navigationFloorTargetY = null
                navigationFloorVerified = false
                navigationArrivalShown = false
                activeRouteIndex = 1
                resetOfflineVisualSamples()
                resetNavigationContinuity()
                resetNavigationCalibration()
                setNavigationArrowVisible(false)
                setNavigationHud(
                    if (target != null) "Stop and match the photo for " + target.label
                    else "Return to the saved start and look at the same surface.",
                )
            }

            if (!navigationMode && mappingStartQrVisible && !qrPlacementMode) {
                drawLockedMappingStartQr(camera)
            }

            if (qrPlacementMode) {
                handleQrPlacementFrame(
                    frame = frame,
                    currentPose = currentPose,
                    camera = camera,
                )
                return
            }

            if (mappingVisualAnchorEnabled) {
                val locked = tryLockMappingStartQr(
                    activeSession = activeSession,
                    currentPose = currentPose,
                )
                if (!locked) {
                    emitTrackingState("TRACKING")
                    return
                }
            }

            if (navigationMode && navigationTrackingLost) {
                if (!handleNavigationTrackingRecovery(
                        currentPose = currentPose,
                        timestampNanos = frame.timestamp,
                    )
                ) {
                    return
                }
            }

            // A pose event itself tells Flutter that tracking is healthy.
            // Reset the status de-duplication latch so a future PAUSED state
            // will still be delivered even if it has the same reason as before.
            lastCameraTrackingState = "TRACKING"
            lastCameraTrackingReason = null

            if (navigationMode) {
                if (!navigationAligned &&
                    navigationOfflineEnabled &&
                    navigationCalibrationStart == null
                ) {
                    val scanner = navigationScanner
                    if (scanner?.finding == true) {
                        tryFindMe(scanner, activeSession, frame, currentPose)
                    } else if (scanner != null) {
                        tryLockScene(scanner, activeSession, frame, currentPose)
                    } else tryLockOfflineVisualStart(
                        activeSession = activeSession,
                        currentCameraPose = currentPose,
                        frameTimestampNanos = frame.timestamp,
                    )
                }

                if (!navigationAligned &&
                    !navigationOfflineEnabled &&
                    navigationVisualAnchorEnabled &&
                    navigationCalibrationStart == null
                ) {
                    tryLockVisualAnchor(
                        activeSession = activeSession,
                        currentPose = currentPose,
                    )
                }

                if (navigationManualResetRequested) {
                    navigationManualResetRequested = false
                    resetNavigationCalibration()
                    releaseNavigationAnchor()
                    navigationAligned = false
                    alignmentRequested = false
                    navigationQuickAlignRequested = false
                    resetNavigationContinuity()
                    navigationArrivalShown = false
                    activeRouteIndex = 1
                    mainHandler.post {
                        navigationQuickAlignButton?.visibility =
                            if (navigationVerifiedOfflineRequired) View.GONE else View.VISIBLE
                        navigationAlignButton?.apply {
                            visibility = if (navigationVerifiedOfflineRequired) View.GONE else View.VISIBLE
                            isEnabled = true
                            alpha = 1f
                            text = "WALK ALIGN"
                        }
                        navigationReanchorButton?.visibility = View.GONE
                    }
                    setNavigationArrowVisible(false)
                    setNavigationHud(
                        "RE-ALIGN START: return to the exact mapped start. " +
                            "Face the first real hallway and tap FACE PATH & START. " +
                            "This is manual alignment, not visual relocalization.",
                    )
                }
                if (navigationQuickAlignRequested && !navigationAligned) {
                    navigationQuickAlignRequested = false
                    alignmentRequested = false
                    completeOneTapHeadingAlignment(currentPose)
                }
                if (alignmentRequested && !navigationAligned) {
                    if (navigationCalibrationStart == null) {
                        captureNavigationCalibrationStart(currentPose)
                    } else if (navigationCalibrationReady) {
                        completeNavigationCalibration(currentPose)
                    }
                    alignmentRequested = false
                }

                if (!navigationAligned) {
                    if (navigationCalibrationStart != null) {
                        updateNavigationCalibrationProgress(
                            currentPose = currentPose,
                            timestampNanos = frame.timestamp,
                        )
                    }
                    emitTrackingState("TRACKING")
                    if (!navigationArrivalShown) setNavigationArrowVisible(false)
                    return
                }

                if (navigationPositionUncertain) {
                    return
                }

                val routeAnchor = navigationWorldAnchor
                if (routeAnchor == null ||
                    routeAnchor.trackingState != TrackingState.TRACKING
                ) {
                    setNavigationArrowVisible(false)
                    if (navigationOfflineEnabled && navigationOfflineLastLockNanos > 0L) {
                        if (navigationOfflineAnchorPausedSinceNanos == 0L) {
                            navigationOfflineAnchorPausedSinceNanos = frame.timestamp
                        }
                        // Only immediately after the initial lock, and only
                        // once: never silently relocate a route during a walk.
                        val justLocked = frame.timestamp - navigationOfflineLastLockNanos <
                            6_000_000_000L
                        val pausedLongEnough =
                            frame.timestamp - navigationOfflineAnchorPausedSinceNanos >
                                1_200_000_000L
                        if (justLocked && pausedLongEnough &&
                            navigationOfflineAutoRecoveryAttempts < 1
                        ) {
                            navigationOfflineAutoRecoveryAttempts++
                            logOfflineDiagnostic(
                                "EARLY_ANCHOR_AUTO_RELOCK",
                                "anchor pause >1.2s inside first 6s after lock",
                            )
                            navigationOfflineRescanRequested = true
                            setNavigationHud(
                                "START ANCHOR UNSTABLE — automatically " +
                                    "re-verifying the saved entrance. Stay nearby.",
                            )
                            return
                        }
                    }
                    if (navigationOfflineEnabled) {
                        logOfflineDiagnostic(
                            "ANCHOR_NOT_TRACKING",
                            "state=${routeAnchor?.trackingState?.name ?: "NULL"}",
                        )
                    }
                    setNavigationHud(
                        if (routeAnchor?.trackingState == TrackingState.STOPPED) {
                            "ANCHOR LOST — scan a known location before continuing."
                        } else {
                            "ANCHOR TRACKING PAUSED — stop walking and keep visible detail in frame."
                        },
                    )
                    if (routeAnchor?.trackingState == TrackingState.STOPPED) {
                        mainHandler.post {
                            navigationReanchorButton?.visibility =
                                android.view.View.VISIBLE
                        }
                    }
                    return
                }

                navigationOfflineAnchorPausedSinceNanos = 0L
                if (!acceptNavigationPose(
                        currentPose = currentPose,
                        timestampNanos = frame.timestamp,
                    )
                ) {
                    return
                }

                if (navigationHeightAware && !updateLocalRouteAnchor(
                        activeSession, currentPose, frame.timestamp)) return
                val local = navigationLocalPosition(currentPose)
                val worldBasis = navigationWorldBasis()
                emitHorizontalPose(
                    currentPose = currentPose,
                    local = local,
                    timestampNanos = frame.timestamp,
                    originForwardX = worldBasis.forwardX,
                    originForwardZ = worldBasis.forwardZ,
                    originRightX = worldBasis.rightX,
                    originRightZ = worldBasis.rightZ,
                )

                if (navigationOfflineEnabled) {
                    drawOfflineNavigationStartMarker(camera)
                }

                if (navigationOfflineEnabled && !navigationFloorVerified &&
                    !navigationHeightAware) {
                    val floorY = findTrackedNavigationFloor(
                        activeSession = activeSession,
                        cameraPose = currentPose,
                    )
                    if (floorY != null) {
                        navigationFloorTargetY = floorY
                        navigationFloorVerified = true
                    }
                }
                // Ease the ribbon onto the measured pavement height.
                val targetFloor = navigationFloorTargetY
                val currentFloor = navigationRouteWorldY
                if (!navigationHeightAware &&
                    targetFloor != null && currentFloor != null) {
                    val delta = targetFloor - currentFloor
                    if (kotlin.math.abs(delta) <= 0.025f) {
                        navigationRouteWorldY = targetFloor
                        navigationFloorTargetY = null
                    } else {
                        navigationRouteWorldY = currentFloor +
                            delta.coerceIn(-0.025f, 0.025f)
                    }
                }

                val worldPoints = routeWorldPoints()
                val match = if (navigationHeightAware) {
                    val window = routeWindow ?: return
                    window.locate(activeRouteIndex,
                        floatArrayOf(local.right, navigationUserMeasuredUp(local), local.forward),
                        frame.timestamp)
                } else null
                updateNavigationProgress(
                    match = match,
                    currentPose = currentPose,
                    local = local,
                    worldPoints = worldPoints,
                    timestampNanos = frame.timestamp,
                )

                if (worldPoints.isNotEmpty() &&
                    activeRouteIndex < worldPoints.size &&
                    !navigationPositionUncertain && navigationRouteMismatchSinceNanos == 0L
                ) {
                    if (navigationHeightAware) {
                        // Clip the measured route, including long individual
                        // segments, to a genuinely local metric window.
                        val chunk = RouteWindow.ribbon(worldPoints,
                            navigationWorldAnchor?.pose?.translation ?: return, match ?: return)
                        if (chunk != null) {
                            breadcrumbRenderer.draw(
                                camera, chunk.points, 1, null, null,
                                drawDestination = chunk.reachesDestination,
                            )
                        } else {
                            setNavigationArrowVisible(false)
                            setNavigationHud("LOCAL PATH UNAVAILABLE — stop and check position.")
                        }
                    } else {
                        breadcrumbRenderer.draw(
                            camera, worldPoints, activeRouteIndex,
                            navigationUserWorldPoint(local),
                            if (navigationOfflineEnabled) routeAnchor.pose.translation else null,
                        )
                    }
                }
                return
            }

            // Record walking points in the LIVE start anchor's frame.
            // ARCore can revise world coordinates during long sessions; the
            // placement-time translation/yaw is not an immutable world frame.
            // Keeping the route relative to the anchor prevents a gradual
            // mismatch between the saved path and the saved QR reference.
            refreshMappingFrameFromStartAnchor()
            if (trackingOriginPosition == null) {
                establishTrackingOrigin(currentPose)
            }

            val local = trackingLocalPosition(currentPose)
            emitHorizontalPose(
                currentPose = currentPose,
                local = local,
                timestampNanos = frame.timestamp,
                originForwardX = trackingForwardX,
                originForwardZ = trackingForwardZ,
                originRightX = trackingRightX,
                originRightZ = trackingRightZ,
            )
            if (continuous3DPreviewEnabled) {
                val world = continuous3DWorldPoints()
                if (world.size >= 2) {
                    // Draw the ENTIRE original 3D staircase trace; no fake
                    // target direction, floor-flattening or route teleport.
                    breadcrumbRenderer.draw(
                        camera,
                        world,
                        1,
                    )
                }
            }
        } catch (error: CameraNotAvailableException) {
            emitError("CAMERA_NOT_AVAILABLE", error.message)
        } catch (error: Exception) {
            emitError(error.javaClass.simpleName, error.message)
        }
    }

    private data class LocalPosition(
        val right: Float,
        val up: Float,
        val forward: Float,
    )

    private fun horizontalForward(pose: Pose): FloatArray {
        val forward = pose.getTransformedAxis(2, -1.0f)
        val length = sqrt(
            forward[0] * forward[0] +
                forward[2] * forward[2],
        )

        if (length < 0.0001f) {
            return floatArrayOf(0f, 0f, -1f)
        }

        return floatArrayOf(
            forward[0] / length,
            0f,
            forward[2] / length,
        )
    }

    private fun refreshMappingFrameFromStartAnchor() {
        val anchor = mappingStartWorldAnchor ?: return
        if (anchor.trackingState != TrackingState.TRACKING) return
        val pose = anchor.pose
        val forward = pose.getTransformedAxis(2, -1f)
        val horizontalLength = sqrt(
            forward[0] * forward[0] + forward[2] * forward[2],
        )
        if (horizontalLength < 0.1f) return
        trackingOriginPosition = pose.translation.copyOf()
        trackingForwardX = forward[0] / horizontalLength
        trackingForwardZ = forward[2] / horizontalLength
        trackingRightX = -trackingForwardZ
        trackingRightZ = trackingForwardX
    }

    private fun establishTrackingOrigin(pose: Pose) {
        val forward = horizontalForward(pose)
        trackingOriginPosition = pose.translation.copyOf()
        trackingForwardX = forward[0]
        trackingForwardZ = forward[2]
        trackingRightX = -trackingForwardZ
        trackingRightZ = trackingForwardX
    }

    private fun clearTrackingOrigin() {
        trackingOriginPosition = null
        trackingForwardX = 0f
        trackingForwardZ = -1f
        trackingRightX = 1f
        trackingRightZ = 0f
    }

    private fun tryLockMappingStartQr(
        activeSession: Session,
        currentPose: Pose,
    ): Boolean {
        if (!mappingVisualAnchorEnabled) return true

        val target = activeSession
            .getAllTrackables(AugmentedImage::class.java)
            .firstOrNull { image ->
                image.name == mappingVisualImageName &&
                    image.trackingState == TrackingState.TRACKING &&
                    image.trackingMethod ==
                        AugmentedImage.TrackingMethod.FULL_TRACKING
            }
            ?: run {
                resetMappingVisualSamples()
                setMappingVisualHud(
                    "LOOK FOR START QR — point the camera at the upright " +
                        "16 cm ${mappingVisualAnchorLabel} QR.",
                )
                return false
            }

        val imagePose = target.centerPose
        val position = imagePose.translation
        var normal = imagePose.getTransformedAxis(1, 1f)

        val toCameraX = currentPose.tx() - position[0]
        val toCameraY = currentPose.ty() - position[1]
        val toCameraZ = currentPose.tz() - position[2]
        val facingDot =
            normal[0] * toCameraX +
                normal[1] * toCameraY +
                normal[2] * toCameraZ
        if (facingDot < 0f) {
            normal = floatArrayOf(-normal[0], -normal[1], -normal[2])
        }

        val horizontalLength = sqrt(
            normal[0] * normal[0] + normal[2] * normal[2],
        )
        if (horizontalLength < 0.35f) {
            resetMappingVisualSamples()
            setMappingVisualHud(
                "QR DETECTED, BUT NOT UPRIGHT — hold/mount it vertically.",
            )
            return false
        }

        val forwardX = normal[0] / horizontalLength
        val forwardZ = normal[2] / horizontalLength

        mappingVisualSampleCount++
        mappingVisualPositionX += position[0]
        mappingVisualPositionY += position[1]
        mappingVisualPositionZ += position[2]
        mappingVisualForwardX += forwardX
        mappingVisualForwardZ += forwardZ

        if (mappingVisualSampleCount < mappingVisualSamplesRequired) {
            setMappingVisualHud(
                "START QR DETECTED — hold steady " +
                    "$mappingVisualSampleCount/$mappingVisualSamplesRequired",
            )
            return false
        }

        val n = mappingVisualSampleCount.toFloat()
        val originX = mappingVisualPositionX / n
        val originY = mappingVisualPositionY / n
        val originZ = mappingVisualPositionZ / n
        var averageForwardX = mappingVisualForwardX / n
        var averageForwardZ = mappingVisualForwardZ / n
        val forwardLength = sqrt(
            averageForwardX * averageForwardX +
                averageForwardZ * averageForwardZ,
        )
        if (forwardLength < 0.20f) {
            resetMappingVisualSamples()
            return false
        }
        averageForwardX /= forwardLength
        averageForwardZ /= forwardLength

        trackingOriginPosition = floatArrayOf(originX, originY, originZ)
        trackingForwardX = averageForwardX
        trackingForwardZ = averageForwardZ
        trackingRightX = -trackingForwardZ
        trackingRightZ = trackingForwardX

        mappingVisualAnchorEnabled = false
        resetMappingVisualSamples()
        finishMappingVisualOverlay()
        emitStatus("MAPPING_START_QR_LOCKED")
        return true
    }

    private fun setMappingVisualHud(text: String) {
        if (mappingVisualLastHudText == text) return
        mappingVisualLastHudText = text
        mainHandler.post {
            mappingVisualStatusText?.text = text
        }
    }
    private fun configureOfflineVisualStart(
        png: ByteArray?,
        widthMeters: Float?,
        offsetX: Float?,
        offsetY: Float?,
        offsetZ: Float?,
        forwardX: Float?,
        forwardY: Float?,
        forwardZ: Float?,
    ): Boolean {
        clearOfflineVisualStartConfiguration()

        if (png == null ||
            png.isEmpty() ||
            widthMeters == null ||
            widthMeters <= 0f ||
            offsetX == null ||
            offsetY == null ||
            offsetZ == null ||
            forwardX == null ||
            forwardY == null ||
            forwardZ == null
        ) {
            return false
        }

        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
            ?: return false

        navigationOfflineReferenceBitmap = bitmap
        navigationOfflineReferenceWidthMeters = widthMeters
        navigationOfflineStartOffsetX = offsetX
        navigationOfflineStartOffsetY = offsetY
        navigationOfflineStartOffsetZ = offsetZ
        navigationOfflineStartForwardX = forwardX
        navigationOfflineStartForwardY = forwardY
        navigationOfflineStartForwardZ = forwardZ
        navigationOfflineEnabled = true
        resetOfflineVisualSamples()
        return true
    }

    private fun configureOfflineExtraReference(json: String?) {
        navigationOfflineExtraReference?.bitmap?.recycle()
        navigationOfflineExtraReference = null
        if (json.isNullOrBlank()) return
        try {
            val objectData = JSONObject(json)
            val bytes = Base64.decode(
                objectData.getString("png_b64"),
                Base64.DEFAULT,
            )
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: return
            val width = objectData.getDouble("offline_reference_width_m").toFloat()
            if (!width.isFinite() || width <= 0.05f || width > 4f) {
                bitmap.recycle()
                return
            }
            navigationOfflineExtraReference = OfflineExtraReference(
                bitmap = bitmap,
                widthMeters = width,
                offsetX = objectData.getDouble("offline_start_offset_x").toFloat(),
                offsetY = objectData.getDouble("offline_start_offset_y").toFloat(),
                offsetZ = objectData.getDouble("offline_start_offset_z").toFloat(),
                forwardX = objectData.getDouble("offline_start_forward_x").toFloat(),
                forwardY = objectData.getDouble("offline_start_forward_y").toFloat(),
                forwardZ = objectData.getDouble("offline_start_forward_z").toFloat(),
            )
        } catch (_: Exception) {
            // Invalid optional metadata must never break the primary reference.
        }
    }

    private fun configureRouteScenes(raw: List<Map<String, Any?>>): Boolean {
        clearOfflineVisualStartConfiguration()
        val scenes = try {
            raw.map { RouteScene.decode(it, navigationPoints.size) }
        } catch (_: Exception) {
            return false
        }
        if (scenes.first().index != 0) return false
        routeScenes = scenes
        selectedScene = scenes.first()
        navigationScanner = EntranceScanner(scenes.first().model)
        navigationOfflineEnabled = true
        return true
    }

    private fun beginSceneScan(scene: RouteScene) {
        selectedScene = scene
        navigationScanner = EntranceScanner(scene.model)
        mainHandler.post {
            if (selectedScene !== scene || !navigationMode) return@post
            guideCaption?.visibility = View.GONE
            scenePhotoView?.setOnClickListener(null)
            scenePhotoView?.visibility = View.VISIBLE
            scenePhotoView?.setImageBitmap(scene.preview())
            scenePhotoView?.contentDescription = "Saved view of " + scene.label
            if (routeScenes.size > 1) {
                navigationReanchorButton?.text = "CHANGE CHECKPOINT"
                navigationReanchorButton?.visibility = View.VISIBLE
            }
            navigationScanProgressCard?.visibility = View.VISIBLE
            navigationScanProgressBar?.progress = 0
            navigationScanProgressLabel?.text = scene.label
        }
    }

    private fun clearOfflineVisualStartConfiguration() {
        findMe = null
        findRequest = null
        findStartedAt = 0L
        findNextAttempt = 0L
        guideTitle = null
        guideCaption = null
        installedStartId = null
        regularEntranceSearch = false
        navigationScanner = null
        selectedScene = null
        requestedScene = null
        routeScenes = emptyList()
        scenePhotoView = null
        navigationOfflineExtraReference?.bitmap?.recycle()
        navigationOfflineExtraReference = null
        navigationOfflineReferenceBitmap?.recycle()
        navigationOfflineReferenceBitmap = null
        navigationOfflineReferenceWidthMeters = 0f
        navigationOfflineStartOffsetX = 0f
        navigationOfflineStartOffsetY = 0f
        navigationOfflineStartOffsetZ = 0f
        navigationOfflineStartForwardX = 0f
        navigationOfflineStartForwardY = 0f
        navigationOfflineStartForwardZ = -1f
        navigationOfflineEnabled = false
        resetOfflineVisualSamples()
    }

    private fun resetOfflineChallenger() {
        navigationOfflineChallengerSamples.clear()
        navigationOfflineChallengerFirstSampleNanos = 0L
        navigationOfflineChallengerFirstCameraX = 0f
        navigationOfflineChallengerFirstCameraZ = 0f
        navigationOfflineChallengerReferenceNormal = floatArrayOf(0f, 0f, 1f)
        navigationOfflineChallengerBaseline = 0f
    }

    private fun resetOfflineVisualSamples() {
        navigationOfflinePoseSamples.clear()
        resetOfflineChallenger()
        navigationOfflineLastProcessedNanos = 0L
        navigationOfflineFreshSamplesAfterLoss = 0
        navigationOfflineIndependentReferenceAgreements = 0
        navigationOfflineSampleCount = 0
        navigationOfflinePositionX = 0f
        navigationOfflinePositionY = 0f
        navigationOfflinePositionZ = 0f
        navigationOfflineForwardX = 0f
        navigationOfflineForwardZ = 0f
        navigationOfflineCandidateImageName = null
        navigationOfflineFirstSampleNanos = 0L
        navigationOfflineLastSampleNanos = 0L
        navigationOfflineLastObservedNanos = 0L
        navigationOfflinePoseOutliers = 0
        navigationOfflineFirstCameraX = 0f
        navigationOfflineFirstCameraY = 0f
        navigationOfflineFirstCameraZ = 0f
        navigationOfflineFirstReferenceNormal = floatArrayOf(0f, 0f, 1f)
        navigationOfflineMaxCameraBaseline = 0f
        navigationOfflineBestDisplayProgress = 0
    }

    private fun offlineVerificationProgress(timestampNanos: Long): Int {
        if (navigationOfflineSampleCount == 0) return 0
        val sampleRatio =
            (navigationOfflineSampleCount.toFloat() /
                navigationOfflineSamplesRequired).coerceIn(0f, 1f)
        val durationRatio = (
            (timestampNanos - navigationOfflineFirstSampleNanos)
                .coerceAtLeast(0L).toFloat() /
                navigationOfflineMinObservationNanos
        ).coerceIn(0f, 1f)
        val viewpointRatio =
            (navigationOfflineMaxCameraBaseline /
                navigationOfflineViewpointMeters).coerceIn(0f, 1f)
        val spread = calculateOfflinePoseSpread()
        // Mandatory quality gate: progress can approach 100 only when the
        // recent observations agree in BOTH position and heading. This is
        // verification completeness, not probability of absolute map accuracy.
        val stable = spread != null &&
            spread.positionRmsCm <= 4.5f &&
            spread.headingMaxDegrees <= 3.10f
        return ((0.25f * sampleRatio + 0.15f * durationRatio +
            0.35f * viewpointRatio +
            (if (stable) 0.25f else 0f)) * 100f).toInt().coerceIn(0, 99)
    }

    private data class OfflinePoseSpread(
        val positionRmsCm: Float,
        val headingMaxDegrees: Float,
    )

    private fun calculateOfflinePoseSpread(): OfflinePoseSpread? {
        val count = navigationOfflinePoseSamples.size
        if (count < 2) return null
        val n = count.toFloat()
        val avgX = navigationOfflinePositionX / n
        val avgY = navigationOfflinePositionY / n
        val avgZ = navigationOfflinePositionZ / n
        var meanForwardX = navigationOfflineForwardX / n
        var meanForwardZ = navigationOfflineForwardZ / n
        val forwardLength = sqrt(meanForwardX * meanForwardX +
            meanForwardZ * meanForwardZ)
        if (forwardLength < 0.001f) return null
        meanForwardX /= forwardLength
        meanForwardZ /= forwardLength
        var squaredError = 0f
        var worstAngle = 0f
        for (sample in navigationOfflinePoseSamples) {
            val dx = sample.x - avgX
            val dy = sample.y - avgY
            val dz = sample.z - avgZ
            squaredError += dx * dx + dy * dy + dz * dz
            val cosine = (sample.forwardX * meanForwardX +
                sample.forwardZ * meanForwardZ).coerceIn(-1f, 1f)
            worstAngle = maxOf(worstAngle,
                acos(cosine) * (180f / Math.PI.toFloat()))
        }
        return OfflinePoseSpread(
            positionRmsCm = sqrt(squaredError / n) * 100f,
            headingMaxDegrees = worstAngle,
        )
    }

    private fun logOfflineDiagnostic(event: String, details: String) {
        val now = SystemClock.elapsedRealtime()
        // Avoid spamming the clipboard ring or Android logcat at frame rate.
        if (event == navigationOfflineLastDiagnosticReason &&
            now - navigationOfflineLastDiagnosticReasonAtMillis < 1_500L) {
            return
        }
        navigationOfflineLastDiagnosticReason = event
        navigationOfflineLastDiagnosticReasonAtMillis = now
        val line = "${now}ms | $event | $details"
        if (event == "START_LOCK_ACCEPTED") {
            navigationOfflineLastAcceptedLockSummary = line
        } else if (event == "SAME_SESSION_RELOCK_DELTA") {
            navigationOfflineLastRelockComparison = line
        }
        synchronized(navigationOfflineDiagnosticLines) {
            if (navigationOfflineDiagnosticLines.size >= navigationOfflineDiagnosticCapacity) {
                navigationOfflineDiagnosticLines.removeFirst()
            }
            navigationOfflineDiagnosticLines.addLast(line)
        }
        Log.i(navigationOfflineDiagnosticTag, line)
    }

    private fun updateOfflineScanUi(
        frameTimestampNanos: Long,
        stage: String,
        force: Boolean = false,
    ) {
        if (!navigationOfflineEnabled) return
        if (!force && navigationOfflineLastProgressUpdateNanos != 0L &&
            frameTimestampNanos -
                navigationOfflineLastProgressUpdateNanos < 300_000_000L) {
            return
        }
        navigationOfflineLastProgressUpdateNanos = frameTimestampNanos
        val currentProgress = offlineVerificationProgress(frameTimestampNanos)
        navigationOfflineBestDisplayProgress =
            maxOf(navigationOfflineBestDisplayProgress, currentProgress)
        val progress = navigationOfflineBestDisplayProgress
        val spread = calculateOfflinePoseSpread()
        val details = buildString {
            append("Frames ")
            append(navigationOfflineSampleCount)
            append("/")
            append(navigationOfflineSamplesRequired)
            append(" • Move ")
            append(String.format(java.util.Locale.US, "%.1f",
                navigationOfflineMaxCameraBaseline * 100f))
            append("/")
            append(String.format(java.util.Locale.US, "%.1f",
                navigationOfflineViewpointMeters * 100f))
            append(" cm")
            if (navigationOfflineChallengerSamples.isNotEmpty()) {
                append(" • Alt ")
                append(navigationOfflineChallengerSamples.size)
            }
            if (spread != null) {
                append(" • RMS ")
                append(String.format(java.util.Locale.US, "%.1f",
                    spread.positionRmsCm))
                append(" cm")
                append(" • Yaw ")
                append(String.format(java.util.Locale.US, "%.1f",
                    spread.headingMaxDegrees))
                append("°")
            }
        }
        mainHandler.post {
            navigationScanProgressCard?.visibility = View.VISIBLE
            navigationScanProgressBar?.progress = progress
            navigationScanProgressLabel?.text =
                "$stage • $progress% best scan evidence"
            navigationScanDiagnosticsText?.text = details
        }
        if (frameTimestampNanos - navigationOfflineLastDiagnosticSampleNanos >=
            1_000_000_000L) {
            navigationOfflineLastDiagnosticSampleNanos = frameTimestampNanos
            logOfflineDiagnostic(
                "SAMPLE",
                "phase=$stage progress=$progress% $details",
            )
        }
    }

    private fun markOfflineScanLocked() {
        mainHandler.post {
            // The bar is for scanning, not a permanent overlay on the route.
            navigationScanProgressBar?.progress = 100
            navigationScanProgressLabel?.text = "START VERIFIED • 100%"
            navigationScanProgressCard?.visibility = View.GONE
        }
    }

    private fun copyOfflineDiagnostics() {
        val payload = buildString {
            appendLine("AR Campus Navigation — V26 offline scan")
            appendLine("ARCore world coordinates are session-local; do not compare")
            appendLine("raw XYZ from different app launches as absolute meters.")
            appendLine("Accepted locks: $navigationOfflineTotalAcceptedLocks")
            appendLine("Ignored pose outliers: $navigationOfflineTotalOutliers")
            appendLine("Consensus switches: $navigationOfflineTotalHypothesisSwitches")
            appendLine("Prolonged reference losses: $navigationOfflineTotalReferenceLosses")
            appendLine("Independent-reference disagreements: " +
                navigationOfflineTotalReferenceDisagreements)
            appendLine("Last lock: " +
                (navigationOfflineLastAcceptedLockSummary ?: "NONE IN SESSION"))
            appendLine("Last same-session relock: " +
                (navigationOfflineLastRelockComparison ?: "NONE"))
            appendLine()
            synchronized(navigationOfflineDiagnosticLines) {
                for (line in navigationOfflineDiagnosticLines) appendLine(line)
            }
        }
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        clipboard.setPrimaryClip(
            ClipData.newPlainText("AR localization diagnostics", payload),
        )
        Toast.makeText(activity,
            "Localization diagnostics copied", Toast.LENGTH_SHORT).show()
    }

    private data class OfflineStartEstimate(
        val x: Float,
        val y: Float,
        val z: Float,
        val forwardX: Float,
        val forwardZ: Float,
    )

    private fun estimateOfflineStart(image: AugmentedImage): OfflineStartEstimate? {
        val extra = if (image.name == navigationOfflineExtraImageName) {
            navigationOfflineExtraReference ?: return null
        } else {
            null
        }
        val dx = extra?.offsetX ?: navigationOfflineStartOffsetX
        val dy = extra?.offsetY ?: navigationOfflineStartOffsetY
        val dz = extra?.offsetZ ?: navigationOfflineStartOffsetZ
        val forwardX = extra?.forwardX ?: navigationOfflineStartForwardX
        val forwardY = extra?.forwardY ?: navigationOfflineStartForwardY
        val forwardZ = extra?.forwardZ ?: navigationOfflineStartForwardZ

        val pose = image.centerPose
        val xAxis = pose.getTransformedAxis(0, 1f)
        val yAxis = pose.getTransformedAxis(1, 1f)
        val zAxis = pose.getTransformedAxis(2, 1f)
        val center = pose.translation
        val resultX = center[0] + xAxis[0] * dx + yAxis[0] * dy + zAxis[0] * dz
        val resultY = center[1] + xAxis[1] * dx + yAxis[1] * dy + zAxis[1] * dz
        val resultZ = center[2] + xAxis[2] * dx + yAxis[2] * dy + zAxis[2] * dz
        val worldFx = xAxis[0] * forwardX + yAxis[0] * forwardY + zAxis[0] * forwardZ
        val worldFz = xAxis[2] * forwardX + yAxis[2] * forwardY + zAxis[2] * forwardZ
        val length = sqrt(worldFx * worldFx + worldFz * worldFz)
        if (length < 0.2f || !length.isFinite()) return null
        if (!resultX.isFinite() || !resultY.isFinite() || !resultZ.isFinite()) return null
        return OfflineStartEstimate(
            x = resultX, y = resultY, z = resultZ,
            forwardX = worldFx / length, forwardZ = worldFz / length,
        )
    }
    /**
     * Horizontal phone travel tangent to the saved reference surface.
     * Do not count phone rotation or a forward/backward camera move into a wall.
     */
    private fun offlineCameraBaseline(
        currentPose: Pose,
        startX: Float,
        startZ: Float,
        normal: FloatArray,
    ): Float {
        val cameraDx = currentPose.tx() - startX
        val cameraDz = currentPose.tz() - startZ
        val nx = normal[0]
        val nz = normal[2]
        val length = sqrt(nx * nx + nz * nz)
        return if (length < 0.1f) {
            sqrt(cameraDx * cameraDx + cameraDz * cameraDz)
        } else {
            abs(cameraDx * (-nz / length) + cameraDz * (nx / length))
        }
    }

    /**
     * A persistent inconsistent estimate forms a SECOND hypothesis instead
     * of immediately deleting the first one. Only a temporally coherent
     * challenger (12 independently spaced frames over >=700ms) may replace
     * the old candidate. Either hypothesis still needs the normal final
     * parallax + RMS + yaw checks before a route can be shown.
     *
     * This cannot distinguish two visually identical physical wall patterns:
     * a second independent visual reference or physical calibration is still
     * required for a high-confidence building-level placement.
     */
    private fun considerOfflineChallenger(
        estimate: OfflineStartEstimate,
        currentPose: Pose,
        referenceNormal: FloatArray,
        frameTimestampNanos: Long,
    ): Boolean {
        val challenger = navigationOfflineChallengerSamples
        if (challenger.isNotEmpty()) {
            val n = challenger.size.toFloat()
            var ax = 0f
            var ay = 0f
            var az = 0f
            var afx = 0f
            var afz = 0f
            for (sample in challenger) {
                ax += sample.x
                ay += sample.y
                az += sample.z
                afx += sample.forwardX
                afz += sample.forwardZ
            }
            val dx = estimate.x - ax / n
            val dy = estimate.y - ay / n
            val dz = estimate.z - az / n
            val distance = sqrt(dx * dx + dy * dy + dz * dz)
            val forwardLength = sqrt(afx * afx + afz * afz)
            val facing = if (forwardLength > 0.1f) {
                (estimate.forwardX * afx + estimate.forwardZ * afz) /
                    forwardLength
            } else {
                -1f
            }
            // A second competing pattern must also form a stable cluster.
            if (distance > 0.07f || facing < 0.998f) {
                resetOfflineChallenger()
            }
        }

        if (challenger.isEmpty()) {
            navigationOfflineChallengerFirstSampleNanos = frameTimestampNanos
            navigationOfflineChallengerFirstCameraX = currentPose.tx()
            navigationOfflineChallengerFirstCameraZ = currentPose.tz()
            navigationOfflineChallengerReferenceNormal = referenceNormal.copyOf()
        }
        challenger.addLast(estimate)
        if (challenger.size > navigationOfflineMaxSamples) {
            challenger.removeFirst()
        }
        navigationOfflineChallengerBaseline = maxOf(
            navigationOfflineChallengerBaseline,
            offlineCameraBaseline(
                currentPose,
                navigationOfflineChallengerFirstCameraX,
                navigationOfflineChallengerFirstCameraZ,
                navigationOfflineChallengerReferenceNormal,
            ),
        )
        val challengerDuration = frameTimestampNanos -
            navigationOfflineChallengerFirstSampleNanos
        if (challenger.size < navigationOfflineSamplesRequired ||
            challengerDuration < navigationOfflineMinObservationNanos
        ) {
            return false
        }

        val adopted = challenger.toList()
        val firstTimestamp = navigationOfflineChallengerFirstSampleNanos
        val firstX = navigationOfflineChallengerFirstCameraX
        val firstZ = navigationOfflineChallengerFirstCameraZ
        val firstNormal = navigationOfflineChallengerReferenceNormal.copyOf()
        val observedBaseline = navigationOfflineChallengerBaseline
        val discarded = navigationOfflineSampleCount
        resetOfflineVisualSamples()
        for (sample in adopted) {
            navigationOfflinePoseSamples.addLast(sample)
            navigationOfflineSampleCount++
            navigationOfflinePositionX += sample.x
            navigationOfflinePositionY += sample.y
            navigationOfflinePositionZ += sample.z
            navigationOfflineForwardX += sample.forwardX
            navigationOfflineForwardZ += sample.forwardZ
        }
        navigationOfflineFirstSampleNanos = firstTimestamp
        navigationOfflineLastSampleNanos = frameTimestampNanos
        navigationOfflineLastProcessedNanos = frameTimestampNanos
        navigationOfflineLastObservedNanos = frameTimestampNanos
        navigationOfflineFirstCameraX = firstX
        navigationOfflineFirstCameraY = currentPose.ty()
        navigationOfflineFirstCameraZ = firstZ
        navigationOfflineFirstReferenceNormal = firstNormal
        navigationOfflineMaxCameraBaseline = observedBaseline
        // The newly promoted pose starts a different evidence hypothesis.
        // The progress bar is reset for that change, but retains its validated
        // sample history and must still reconfirm tracking before lock.
        // A newly promoted hypothesis must demonstrate several fresh
        // observations before lock; adoption itself is never an acceptance.
        navigationOfflineFreshSamplesAfterLoss = 0
        navigationOfflineTotalHypothesisSwitches++
        logOfflineDiagnostic(
            "CONSENSUS_SWITCH",
            "oldFrames=$discarded newFrames=${adopted.size} " +
                "newBaselineCm=" +
                String.format(java.util.Locale.US, "%.1f",
                    observedBaseline * 100f),
        )
        return true
    }

    // Main thread only. A delayed photo response must never replace a
    // newer selection, overwrite a checkpoint scan or revive a closed guide.
    private fun showEntrancePhoto(search: FindMe, index: Int) {
        if (findMe !== search || search.guide < 0 || index == search.displayed) return
        val place = search.places.getOrNull(index) ?: return
        search.displayed = index
        scenePhotoView?.apply {
            setImageDrawable(null)
            contentDescription = "Saved view of ${place.label}. Tap for next photo."
            visibility = View.VISIBLE
        }
        val level = if (place.floor < 0) "B${-place.floor}" else "F${place.floor}"
        guideCaption?.text = "${place.label} • $level\nTap for next photo"
        search.image(place, "photo") { png ->
            if (findMe === search && search.displayed == index && navigationMode) {
                scenePhotoView?.setImageBitmap(BitmapFactory.decodeByteArray(png, 0, png.size))
            }
        }
    }

    // Keep one ARCore session throughout recognition and path selection.
    // Flutter owns the route graph. The render thread alone installs the pose.
    private fun tryFindMe(
        scanner: EntranceScanner, activeSession: Session, frame: Frame, camera: Pose,
    ) {
        val search = findMe ?: return
        val now = frame.timestamp
        if (findStartedAt == 0L) findStartedAt = now
        if (now < findNextAttempt || navigationArrivalShown) return
        fun retry(message: String) {
            findRequest = null
            navigationScanner = scanner.fresh()
            findNextAttempt = now + 1_500_000_000L
            logOfflineDiagnostic("FIND_ME_RETRY", message)
            setNavigationHud(message)
            mainHandler.post {
                navigationScanProgressBar?.progress = 0
                navigationScanProgressLabel?.text = "Waiting for another view"
            }
        }
        val pending = findRequest
        if (pending != null) {
            if (pending.scanner !== scanner) {
                findRequest = null
                return
            }
            if (now - pending.sample.time !in 0L..2_000_000_000L ||
                vectorDistance(camera.translation, pending.sample.camera.translation) > .35f) {
                retry("Hold still while the route opens. Look at the same view again.")
                return
            }
            val answer = pending.answer ?: return
            findRequest = null
            if (answer.message != null) {
                retry(answer.message)
                return
            }
            val place = pending.place
            val label = place.label + " • " + if (place.floor < 0) "B${-place.floor}" else "F${place.floor}"
            if (answer.arrived) {
                installedStartId = place.id
                navigationArrivalShown = true
                navigationOfflineTotalAcceptedLocks++
                markOfflineScanLocked()
                setNavigationArrivalUi()
                logOfflineDiagnostic("FIND_ME_ARRIVED", label)
                emitStatus("ARRIVED")
                return
            }
            val target = answer.scenes.first()
            navigationPoints = answer.points
            navigationStartLabel = place.label
            val startPose = SceneTransforms.recoverStart(pending.marker, target.startFromMarker)
            if (!installOfflineStart(activeSession, camera, now, startPose, target)) {
                navigationPoints = emptyList()
                retry("Could not anchor the route yet. Hold still.")
                return
            }
            routeScenes = answer.scenes
            installedStartId = place.id
            selectedScene = target
            navigationScanner = EntranceScanner(target.model)
            findMe = null
            navigationPreviousOfflineLockPose = startPose
            navigationOfflineTotalAcceptedLocks++
            navigationOfflineLastAcceptedLockSummary = "$label in ${(now-findStartedAt)/1_000_000} ms"
            logOfflineDiagnostic("FIND_ME_LOCKED", "$navigationOfflineLastAcceptedLockSummary " +
                "points=${navigationPoints.size} confirmed=${pending.sample.count}")
            mainHandler.post {
                if (navigationMode && selectedScene === target) {
                    guideTitle?.text = "$label → $navigationDestination"
                    if (search.guide >= 0) {
                        search.image(place, "virtualQr") { png ->
                            if (navigationMode && routeScenes.firstOrNull() === target) {
                                BitmapFactory.decodeByteArray(png, 0, png.size)?.let {
                                    qrPlacementRenderer.setBitmap(it)
                                    navigationStartMarkerBitmap = it
                                }
                            }
                        }
                    }
                    setNavigationAlignedUi()
                }
            }
            return
        }

        val sample = try {
            scanner.poll(frame)
        } catch (error: Exception) {
            Log.e("FindMe", "Scene scan failed", error)
            retry("Could not read this view. Hold the phone steady and try another angle.")
            return
        } ?: return
        if (navigationScanner !== scanner || !navigationMode || navigationAligned ||
            findMe !== search || navigationOfflineRescanRequested) return
        val place = search.places.getOrNull(sample.candidate)
        if (sample.marker != null && place != null) {
            if (vectorDistance(camera.translation, sample.camera.translation) > .35f) {
                retry("Stop walking and look at the same view again.")
                return
            }
            val request = FindMe.Request(scanner, place, sample, SceneTransforms.marker(sample.marker))
            findRequest = request
            setNavigationHud("Found ${place.label}. Checking the route…")
            mainHandler.post {
                if (navigationScanner === scanner && findMe === search) search.resolve(request)
            }
            return
        }
        val label = when {
            sample.ambiguous -> "Multiple matches"
            place != null -> "Checking ${place.label}"
            else -> "Searching ${search.places.size} saved places"
        }
        if (now - navigationOfflineLastDiagnosticSampleNanos >= 1_000_000_000L) {
            navigationOfflineLastDiagnosticSampleNanos = now
            logOfflineDiagnostic("FIND_ME", "$label checked=${sample.checked} " +
                "votes=${sample.count} latencyMs=${(now-sample.time)/1_000_000}")
        }
        setNavigationHud(sample.hint)
        mainHandler.post {
            if (navigationScanner !== scanner || navigationAligned) return@post
            if (place != null && !sample.ambiguous && sample.count >= 2) {
                showEntrancePhoto(search, sample.candidate)
            }
            navigationScanProgressLabel?.text = label
            navigationScanProgressBar?.progress = minOf(90, sample.count*18)
        }
    }

    private fun tryLockScene(
        scanner: EntranceScanner, activeSession: Session, frame: Frame, currentPose: Pose,
    ) {
        val target = selectedScene ?: return
        val result = try {
            scanner.poll(frame)
        } catch (error: Exception) {
            Log.e("Entrance", "Offline recognition failed", error)
            setNavigationHud("Cannot read the entrance. Close and reopen the camera.")
            return
        } ?: return
        if (navigationScanner !== scanner || !navigationMode || navigationAligned ||
            navigationOfflineRescanRequested) return
        val marker = result.marker
        if (marker != null) {
            if (vectorDistance(currentPose.translation, result.camera.translation) > .35f) {
                navigationScanner = EntranceScanner(target.model)
                setNavigationHud("Stop moving and match the photo again.")
                return
            }
            // Reconstruct the SAME start frame even at a later checkpoint.
            // The route, including its stair elevations, stays in that frame.
            val startPose = SceneTransforms.recoverStart(SceneTransforms.marker(marker), target.startFromMarker)
            if (installOfflineStart(activeSession, currentPose, frame.timestamp, startPose, target)) {
                navigationPreviousOfflineLockPose = startPose
                navigationOfflineTotalAcceptedLocks++
                logOfflineDiagnostic("START_LOCK_ACCEPTED",
                    "source=scene index=" + target.index + " samples=" + result.count)
            }
            return
        }
        setNavigationHud(result.hint)
        logOfflineDiagnostic("SCENE_SCAN_" + result.count.coerceAtMost(5),
            "index=" + target.index + " matches=" + result.count + " landmarks=" + target.model.size())
        mainHandler.post {
            if (navigationScanner !== scanner || navigationAligned) return@post
            navigationScanProgressCard?.visibility = View.VISIBLE
            navigationScanProgressLabel?.text = if (result.count == 0) target.label
                else "Checking position and direction…"
            navigationScanProgressBar?.progress = minOf(90, result.count * 18)
        }
    }

    private fun tryLockOfflineVisualStart(
        activeSession: Session,
        currentCameraPose: Pose,
        frameTimestampNanos: Long,
    ): Boolean {
        if (!navigationOfflineEnabled || navigationAligned) return false

        val observed = activeSession
            .getAllTrackables(AugmentedImage::class.java)
            .filter { image ->
                (image.name == navigationOfflineImageName ||
                    (navigationOfflineExtraReference != null &&
                        image.name == navigationOfflineExtraImageName)) &&
                    image.trackingState == TrackingState.TRACKING &&
                    image.trackingMethod == AugmentedImage.TrackingMethod.FULL_TRACKING
            }
        // Prefer the primary reference when both are observed so the chosen
        // coordinate frame never depends on collection iteration order.
        val target = observed.firstOrNull { it.name == navigationOfflineImageName }
            ?: observed.firstOrNull()
            ?: run {
                // Brief AugmentedImage FULL_TRACKING dropouts must not erase
                // the recent valid pose window.
                val recentlySeen = navigationOfflineLastObservedNanos > 0L &&
                    frameTimestampNanos - navigationOfflineLastObservedNanos <=
                        navigationOfflineReferenceGraceNanos
                if (recentlySeen) {
                    navigationOfflineFreshSamplesAfterLoss = 0
                    updateOfflineScanUi(frameTimestampNanos, "DETAIL LOST")
                    setNavigationHud(
                        "START DETAIL TEMPORARILY LOST — keep the saved " +
                            "doorway or sign in view. Evidence is preserved.",
                    )
                } else {
                    if (navigationOfflineSampleCount > 0) {
                        navigationOfflineTotalReferenceLosses++
                        logOfflineDiagnostic(
                            "RESET_REFERENCE_LOST",
                            "lastValidFrames=${navigationOfflineSampleCount}; " +
                                "image not FULL_TRACKING for 2 seconds.",
                        )
                        resetOfflineVisualSamples()
                    }
                    updateOfflineScanUi(frameTimestampNanos, "FINDING START")
                    setNavigationHud(
                        "FINDING START — aim at a DISTINCTIVE saved sign " +
                            "or doorway, not repeating tiles.",
                    )
                }
                return false
            }

        // Skip correlated video frames; the prior code counted three
        // consecutive 30-fps heading glitches as three independent failures.
        if (navigationOfflineLastProcessedNanos > 0L &&
            frameTimestampNanos - navigationOfflineLastProcessedNanos <
                navigationOfflineMinSampleIntervalNanos
        ) {
            return false
        }
        navigationOfflineLastProcessedNanos = frameTimestampNanos
        val estimate = estimateOfflineStart(target) ?: run {
            updateOfflineScanUi(frameTimestampNanos, "REFINING POSE")
            logOfflineDiagnostic("INVALID_REFERENCE_POSE", "Ref=${target.name}")
            setNavigationHud("START IMAGE FOUND — refining its pose.")
            return false
        }
        navigationOfflineLastObservedNanos = frameTimestampNanos
        val startX = estimate.x
        val startY = estimate.y
        val startZ = estimate.z
        val fx = estimate.forwardX
        val fz = estimate.forwardZ

        // When both independently saved scene patches are in view, they must
        // reconstruct the SAME start pose. A plausible-looking but false
        // image match must not swing the entire route into another direction.
        val other = observed.firstOrNull { it.name != target.name }
        if (other != null) {
            val check = estimateOfflineStart(other)
            if (check != null) {
                val dx = startX - check.x
                val dy = startY - check.y
                val dz = startZ - check.z
                val distance = sqrt(dx * dx + dy * dy + dz * dz)
                val alignment = fx * check.forwardX + fz * check.forwardZ
                val angleDifference = acos(alignment.coerceIn(-1f, 1f)) *
                    (180f / Math.PI.toFloat())
                if (distance > 0.10f || alignment < 0.999f) {
                    // Do not merge contradictory physical references. But
                    // neither should one bad match erase good prior samples.
                    navigationOfflineIndependentReferenceAgreements = 0
                    navigationOfflineFreshSamplesAfterLoss = 0
                    navigationOfflineTotalReferenceDisagreements++
                    logOfflineDiagnostic(
                        "REFERENCE_DISAGREEMENT",
                        "positionDeltaCm=" +
                            String.format(java.util.Locale.US, "%.1f",
                                distance * 100f) +
                            " yawDeltaDeg=" +
                            String.format(java.util.Locale.US, "%.1f",
                                angleDifference),
                    )
                    updateOfflineScanUi(frameTimestampNanos,
                        "REFERENCES DISAGREE", force = true)
                    setNavigationHud(
                        "START REFERENCES DISAGREE — cannot lock until the " +
                            "saved landmarks agree. Aim at unique details.",
                    )
                    return false
                }
                navigationOfflineIndependentReferenceAgreements++
                logOfflineDiagnostic(
                    "REFERENCE_AGREEMENT",
                    "positionDeltaCm=" +
                        String.format(java.util.Locale.US, "%.1f", distance * 100f) +
                        " yawDeltaDeg=" +
                        String.format(java.util.Locale.US, "%.1f", angleDifference),
                )
            }
        }
        // A secondary patch is useful corroboration, not available for every
        // legacy saved route. We never pretend a single patch is dual-verified.
        if (other == null) {
            navigationOfflineIndependentReferenceAgreements = 0
        }
        navigationOfflineCandidateImageName = target.name

        // Compare incoming poses against the RECENT window rather than one
        // permanent all-time average. Ignore isolated bad frames; restart only
        // after repeated evidence the old estimate is no longer trustworthy.
        if (navigationOfflineSampleCount > 0) {
            val nPrevious = navigationOfflineSampleCount.toFloat()
            val dx = startX - navigationOfflinePositionX / nPrevious
            val dy = startY - navigationOfflinePositionY / nPrevious
            val dz = startZ - navigationOfflinePositionZ / nPrevious
            val positionError = sqrt(dx * dx + dy * dy + dz * dz)
            val previousForwardX = navigationOfflineForwardX / nPrevious
            val previousForwardZ = navigationOfflineForwardZ / nPrevious
            val facingAgreement = fx * previousForwardX + fz * previousForwardZ
            if (positionError > 0.10f || facingAgreement < 0.996f) {
                navigationOfflinePoseOutliers++
                navigationOfflineTotalOutliers++
                val promoted = considerOfflineChallenger(
                    estimate,
                    currentCameraPose,
                    target.centerPose.getTransformedAxis(1, 1f),
                    frameTimestampNanos,
                )
                logOfflineDiagnostic(
                    if (promoted) "CONSENSUS_PROMOTED" else "POSE_OUTLIER",
                    "rejectedTotal=${navigationOfflineTotalOutliers} " +
                        "positionDeltaCm=" +
                        String.format(java.util.Locale.US, "%.1f",
                            positionError * 100f) +
                        " yawDeltaDeg=" +
                        String.format(java.util.Locale.US, "%.1f",
                            acos(facingAgreement.coerceIn(-1f, 1f)) *
                                (180f / Math.PI.toFloat())) +
                        " challengerFrames=${navigationOfflineChallengerSamples.size}",
                )
                // A rejected observation never contributes to the stored pose
                // or parallax; the prior stable hypothesis is kept intact.
                updateOfflineScanUi(frameTimestampNanos,
                    if (promoted) "NEW STABLE VIEW" else "CHECKING HEADING",
                    force = true)
                setNavigationHud(
                    if (promoted)
                        "NEW CONSISTENT START VIEW — verifying motion again."
                    else
                        "CHECKING HEADING — unstable reference estimate " +
                            "ignored; previous scan evidence preserved.",
                )
                return false
            }
        }
        navigationOfflinePoseOutliers = 0
        resetOfflineChallenger()

        if (navigationOfflineSampleCount == 0) {
            navigationOfflineFirstSampleNanos = frameTimestampNanos
            navigationOfflineFirstCameraX = currentCameraPose.tx()
            navigationOfflineFirstCameraY = currentCameraPose.ty()
            navigationOfflineFirstCameraZ = currentCameraPose.tz()
            navigationOfflineFirstReferenceNormal =
                target.centerPose.getTransformedAxis(1, 1f)
        }
        if (frameTimestampNanos <= navigationOfflineLastSampleNanos) return false
        navigationOfflineLastSampleNanos = frameTimestampNanos
        navigationOfflineFreshSamplesAfterLoss++

        // Parallax is relative to the REFERENCE SURFACE, not the phone.
        // A wall requires sideways translation across it; a floor reference
        // accepts horizontal motion in any direction. Phone rotation alone
        // cannot increase the metric baseline.
        val cameraBaseline = offlineCameraBaseline(
            currentCameraPose,
            navigationOfflineFirstCameraX,
            navigationOfflineFirstCameraZ,
            navigationOfflineFirstReferenceNormal,
        )
        navigationOfflineMaxCameraBaseline =
            maxOf(navigationOfflineMaxCameraBaseline, cameraBaseline)

        navigationOfflinePoseSamples.addLast(estimate)
        navigationOfflineSampleCount++
        navigationOfflinePositionX += startX
        navigationOfflinePositionY += startY
        navigationOfflinePositionZ += startZ
        navigationOfflineForwardX += fx
        navigationOfflineForwardZ += fz

        // Bounded samples prevent early noisy estimates from dominating
        // forever after the user changes viewing angle.
        if (navigationOfflinePoseSamples.size > navigationOfflineMaxSamples) {
            val old = navigationOfflinePoseSamples.removeFirst()
            navigationOfflineSampleCount--
            navigationOfflinePositionX -= old.x
            navigationOfflinePositionY -= old.y
            navigationOfflinePositionZ -= old.z
            navigationOfflineForwardX -= old.forwardX
            navigationOfflineForwardZ -= old.forwardZ
        }

        val hasParallax =
            navigationOfflineMaxCameraBaseline >= navigationOfflineViewpointMeters
        val observedLongEnough =
            frameTimestampNanos - navigationOfflineFirstSampleNanos >=
                navigationOfflineMinObservationNanos
        if (navigationOfflineSampleCount < navigationOfflineSamplesRequired ||
            !observedLongEnough || !hasParallax ||
            navigationOfflineFreshSamplesAfterLoss < 4
        ) {
            val stage = when {
                !hasParallax -> "MOVE SIDEWAYS"
                !observedLongEnough -> "OBSERVING"
                navigationOfflineFreshSamplesAfterLoss < 4 ->
                    "RECONFIRMING VIEW"
                else -> "STABILIZING"
            }
            updateOfflineScanUi(frameTimestampNanos, stage)
            val hint = when {
                !hasParallax ->
                    "Move phone SIDEWAYS ~7 cm while keeping the sign visible."
                !observedLongEnough ->
                    "Hold the reference steady for another moment."
                navigationOfflineFreshSamplesAfterLoss < 4 ->
                    "Reconfirming the saved detail after a tracking interruption."
                else ->
                    "Matching recent views (" + navigationOfflineSampleCount +
                        "/" + navigationOfflineSamplesRequired + " stable frames)."
            }
            setNavigationHud(
                "VERIFYING START — " + hint,
            )
            return false
        }

        val n = navigationOfflineSampleCount.toFloat()
        val px = navigationOfflinePositionX / n
        val py = navigationOfflinePositionY / n
        val pz = navigationOfflinePositionZ / n
        var averageForwardX = navigationOfflineForwardX / n
        var averageForwardZ = navigationOfflineForwardZ / n
        val averageLength = sqrt(
            averageForwardX * averageForwardX +
                averageForwardZ * averageForwardZ,
        )
        if (averageLength < 0.20f) {
            resetOfflineVisualSamples()
            return false
        }
        averageForwardX /= averageLength
        averageForwardZ /= averageLength

        // The threshold above rejects isolated jumps, but a cluster may
        // still be too dispersed to safely restore a multi-meter route.
        var positionalSquaredError = 0f
        var lowestFacingAgreement = 1f
        for (sample in navigationOfflinePoseSamples) {
            val dx = sample.x - px
            val dy = sample.y - py
            val dz = sample.z - pz
            positionalSquaredError += dx * dx + dy * dy + dz * dz
            val agreement = sample.forwardX * averageForwardX +
                sample.forwardZ * averageForwardZ
            lowestFacingAgreement = minOf(lowestFacingAgreement, agreement)
        }
        val positionRms = sqrt(positionalSquaredError / n)
        if (positionRms > 0.045f || lowestFacingAgreement < 0.9985f) {
            val spread = calculateOfflinePoseSpread()
            val headingBad = lowestFacingAgreement < 0.9985f
            logOfflineDiagnostic(
                "POSE_SPREAD_REJECTED",
                "rmsCm=" +
                    String.format(java.util.Locale.US, "%.1f", positionRms * 100f) +
                    " maxYawDeg=" +
                    String.format(java.util.Locale.US, "%.1f",
                        spread?.headingMaxDegrees ?: -1f),
            )
            updateOfflineScanUi(frameTimestampNanos,
                if (headingBad) "HEADING UNSTABLE" else "POSITION UNSTABLE")
            setNavigationHud(
                if (headingBad)
                    "VERIFYING START — heading spread is too high (" +
                        String.format(java.util.Locale.US, "%.1f",
                            spread?.headingMaxDegrees ?: -1f) +
                        "°). Aim at distinct scene details from another angle."
                else
                    "VERIFYING START — position varies by " +
                        String.format(java.util.Locale.US, "%.1f",
                            positionRms * 100f) +
                        " cm RMS. Keep the detailed reference steady.",
            )
            return false
        }

        val startPose = horizontalPoseFromForward(
            position = floatArrayOf(px, py, pz),
            forwardX = averageForwardX,
            forwardZ = averageForwardZ,
        )
        // Re-lock deltas are only meaningful within one continuous ARCore
        // session. We do NOT pretend to compare absolute XYZ after restart.
        val previousLock = navigationPreviousOfflineLockPose
        if (previousLock != null) {
            val old = previousLock.translation
            val now = startPose.translation
            val dx = old[0] - now[0]
            val dy = old[1] - now[1]
            val dz = old[2] - now[2]
            val displacement = sqrt(dx * dx + dy * dy + dz * dz)
            val oldForward = previousLock.getTransformedAxis(2, -1f)
            val newForward = startPose.getTransformedAxis(2, -1f)
            val dot = (oldForward[0] * newForward[0] +
                oldForward[2] * newForward[2]).coerceIn(-1f, 1f)
            val yawDelta = acos(dot) * (180f / Math.PI.toFloat())
            logOfflineDiagnostic(
                "SAME_SESSION_RELOCK_DELTA",
                "positionDeltaCm=" +
                    String.format(java.util.Locale.US, "%.1f",
                        displacement * 100f) +
                    " yawDeltaDeg=" +
                    String.format(java.util.Locale.US, "%.1f", yawDelta) +
                    " (ARCore session may still have drifted)",
            )
        }
        navigationPreviousOfflineLockPose = startPose
        val stableSpread = calculateOfflinePoseSpread()
        navigationOfflineTotalAcceptedLocks++
        logOfflineDiagnostic(
            "START_LOCK_ACCEPTED",
            "source=${target.name}; refs=" +
                (if (navigationOfflineIndependentReferenceAgreements >= 2)
                    "TWO_AGREEING"
                else
                    "SINGLE_ONLY") + "; samples=${navigationOfflineSampleCount}; " +
                "baselineCm=" +
                String.format(java.util.Locale.US, "%.1f",
                    navigationOfflineMaxCameraBaseline * 100f) +
                " rmsCm=" +
                String.format(java.util.Locale.US, "%.1f",
                    stableSpread?.positionRmsCm ?: -1f) +
                " headingMaxDeg=" +
                String.format(java.util.Locale.US, "%.1f",
                    stableSpread?.headingMaxDegrees ?: -1f) +
                " poseXYZ=" +
                String.format(java.util.Locale.US, "(%.3f, %.3f, %.3f)",
                    startPose.tx(), startPose.ty(), startPose.tz()),
        )
        return installOfflineStart(activeSession, currentCameraPose, frameTimestampNanos, startPose)
    }

    private fun installOfflineStart(
        activeSession: Session, currentCameraPose: Pose, frameTimestampNanos: Long,
        startPose: Pose, target: RouteScene? = null,
    ): Boolean {
        // Anchor near the current checkpoint even when the original entrance
        // is on a different floor or hundreds of metres away.
        val offset = target?.startFromMarker?.translation ?: floatArrayOf(0f, 0f, 0f)
        val anchor = try {
            activeSession.createAnchor(SceneTransforms.localAnchor(startPose, offset))
        } catch (_: Exception) {
            setNavigationHud("Hold the phone steady while tracking recovers.")
            return false
        }
        releaseNavigationAnchor()
        navigationWorldAnchor = anchor
        navigationChunkOffset = offset
        navigationOfflineLastLockNanos = frameTimestampNanos
        navigationOfflineAnchorPausedSinceNanos = 0L
        // Estimate a stable, walkable ribbon height about one meter under
        // the phone at the moment the entrance is recognized. It cannot drift
        // when the phone moves later; future floor-plane support can refine it.
        val floorY = findTrackedNavigationFloor(activeSession, currentCameraPose)
        navigationFloorVerified = floorY != null
        navigationFloorTargetY = null
        navigationRouteWorldY = floorY ?: (currentCameraPose.ty() - 1.35f)
        // Camera eye height is NOT the same as the virtual QR's physical
        // height. Use the camera height AT RELOCALIZATION as the zero for
        // subsequent measured stair ascent/descent.
        val scanLocalUp = startPose.inverse().transformPoint(currentCameraPose.translation)[1]
        val recordedLocalUp = navigationPoints.firstOrNull()?.checkpointRelativeUp
            ?.takeIf { it.isFinite() }
        navigationStartCameraLocalUp = if (navigationHeightAware)
            recordedLocalUp ?: scanLocalUp else scanLocalUp
        // A fixed QR-local baseline moves with refinements of the AR anchor.
        // Prefer a plausible measured floor near the saved entrance; never
        // use the scan-time phone height to define the whole recorded ribbon
        // when the checkpoint already contains the recorded camera height.
        val estimatedLocalFloor = (recordedLocalUp ?: scanLocalUp) - 1.35f
        val pointIndex = target?.index ?: 0
        val levelChange = navigationPoints[pointIndex].upMeters - navigationPoints.first().upMeters
        val detectedLocalFloor = floorY?.let { it - startPose.ty() - levelChange }
        navigationRouteAnchorLocalY = if (navigationHeightAware) {
            detectedLocalFloor?.takeIf { abs(it - estimatedLocalFloor) <= 0.55f }
                ?: estimatedLocalFloor
        } else null
        logOfflineDiagnostic("HEIGHT_BASELINE",
            "recordedCameraUp=$recordedLocalUp scanCameraUp=$scanLocalUp " +
                "floorLocal=$navigationRouteAnchorLocalY detected=$detectedLocalFloor")

        // startPose already encodes the recovered world heading. Route basis
        // below is anchor-local; keeping canonical local axes avoids applying
        // the recovered yaw twice.
        navigationForwardX = 0f
        navigationForwardZ = -1f
        navigationRightX = 1f
        navigationRightZ = 0f
        navigationAligned = true
        navigationAnchorLocalized = true
        resetNavigationCalibration()
        resetNavigationContinuity()
        activeRouteIndex = (pointIndex + 1).coerceAtMost(navigationPoints.lastIndex)
        markOfflineScanLocked()
        resetOfflineVisualSamples()
        setNavigationAlignedUi()
        setNavigationHud(
            if (target != null) target.label + " verified. Follow the blue path to " + navigationDestination
            else "Start verified. Follow the blue path toward " + navigationDestination,
        )
        emitStatus("OFFLINE_VISUAL_START_LOCKED")
        return true
    }

    private fun drawOfflineNavigationStartMarker(
        camera: com.google.ar.core.Camera,
    ) {
        if (!navigationAligned || navigationStartMarkerBitmap == null) return
        if (selectedScene != null && (!showSceneQr || selectedScene !== routeScenes.firstOrNull())) return
        val anchor = navigationWorldAnchor ?: return
        if (anchor.trackingState != TrackingState.TRACKING) return

        val pose = navigationMapPose() ?: return
        if (navigationHeightAware && vectorDistance(camera.pose.translation, pose.translation) > 4f) return
        qrPlacementRenderer.draw(
            camera = camera,
            center = pose.translation,
            // The preview uses -anchor.right so its QR front faces the user.
            // Use the same billboard axis after locking/relocalizing.
            rightAxis = pose.getTransformedAxis(0, -1f),
            upAxis = floatArrayOf(0f, 1f, 0f),
            sizeMeters = mappingStartQrWidthMeters.takeIf { it > 0f } ?: 0.16f,
        )
    }

    private fun configureVisualAnchor(
        png: ByteArray?,
        widthMeters: Float?,
        label: String?,
        routeOffsetDegrees: Float?,
    ) {
        clearVisualAnchorConfiguration()

        if (png == null ||
            png.isEmpty() ||
            widthMeters == null ||
            widthMeters <= 0f
        ) {
            return
        }

        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
        if (bitmap == null) {
            navigationVisualSetupWarning =
                "Visual QR image could not be decoded; manual alignment is available."
            return
        }

        navigationVisualAnchorBitmap = bitmap
        navigationVisualAnchorWidthMeters = widthMeters
        navigationVisualAnchorLabel = label ?: navigationStartLabel
        navigationVisualRouteOffsetDegrees = routeOffsetDegrees ?: 0f
        navigationVisualAnchorEnabled = true
        resetVisualAnchorSamples()
    }

    private fun configureVisualImageDatabase(
        activeSession: Session,
        config: Config,
    ) {
        val database = AugmentedImageDatabase(activeSession)
        var added = false

        if (navigationOfflineEnabled) {
            val bitmap = navigationOfflineReferenceBitmap
            if (bitmap != null) {
                try {
                    database.addImage(
                        navigationOfflineImageName,
                        bitmap,
                        navigationOfflineReferenceWidthMeters,
                    )
                    added = true
                } catch (error: Exception) {
                    navigationOfflineEnabled = false
                    navigationVisualSetupWarning =
                        "Offline start reference could not be registered: " +
                            error.javaClass.simpleName
                }
            }
        }

        // Register the optional second natural-image patch in the SAME
        // ARCore database as the primary start image before configuring the session.
        if (navigationOfflineEnabled) {
            navigationOfflineExtraReference?.let { extra ->
                try {
                    database.addImage(
                        navigationOfflineExtraImageName,
                        extra.bitmap,
                        extra.widthMeters,
                    )
                    added = true
                } catch (_: Exception) {
                    // Primary entrance reference remains available.
                }
            }
        }

        if (navigationVisualAnchorEnabled) {
            val bitmap = navigationVisualAnchorBitmap
            if (bitmap != null) {
                try {
                    database.addImage(
                        navigationVisualImageName,
                        bitmap,
                        navigationVisualAnchorWidthMeters,
                    )
                    added = true
                } catch (error: Exception) {
                    navigationVisualAnchorEnabled = false
                    navigationVisualSetupWarning =
                        "ARCore could not register this QR as a visual target " +
                            "(${error.javaClass.simpleName}). Use manual alignment."
                }
            }
        }

        if (mappingVisualAnchorEnabled) {
            val bitmap = mappingVisualAnchorBitmap
            if (bitmap != null) {
                try {
                    database.addImage(
                        mappingVisualImageName,
                        bitmap,
                        mappingVisualAnchorWidthMeters,
                    )
                    added = true
                } catch (error: Exception) {
                    mappingVisualAnchorEnabled = false
                    emitError(
                        "MAPPING_QR_DATABASE_ERROR",
                        "ARCore could not register the mapping start QR: " +
                            error.javaClass.simpleName,
                    )
                }
            }
        }

        if (added) {
            config.augmentedImageDatabase = database
        }
    }

    private fun clearMappingVisualAnchorConfiguration() {
        mappingVisualAnchorBitmap?.recycle()
        mappingVisualAnchorBitmap = null
        mappingVisualAnchorWidthMeters = 0f
        mappingVisualAnchorLabel = ""
        mappingVisualAnchorEnabled = false
        mappingVisualStatusText = null
        mappingVisualLastHudText = null
        resetMappingVisualSamples()
    }

    private fun resetMappingVisualSamples() {
        mappingVisualSampleCount = 0
        mappingVisualPositionX = 0f
        mappingVisualPositionY = 0f
        mappingVisualPositionZ = 0f
        mappingVisualForwardX = 0f
        mappingVisualForwardZ = 0f
    }
    private fun clearVisualAnchorConfiguration() {
        navigationVisualAnchorBitmap?.recycle()
        navigationVisualAnchorBitmap = null
        navigationVisualAnchorWidthMeters = 0f
        navigationVisualAnchorLabel = ""
        navigationVisualRouteOffsetDegrees = 0f
        navigationVisualAnchorEnabled = false
        navigationVisualSetupWarning = null
        resetVisualAnchorSamples()
    }

    private fun resetVisualAnchorSamples() {
        navigationVisualSampleCount = 0
        navigationVisualPositionX = 0f
        navigationVisualPositionZ = 0f
        navigationVisualForwardX = 0f
        navigationVisualForwardZ = 0f
    }

    private fun tryLockVisualAnchor(
        activeSession: Session,
        currentPose: Pose,
    ): Boolean {
        if (!navigationVisualAnchorEnabled || navigationAligned) return false

        val target = activeSession
            .getAllTrackables(AugmentedImage::class.java)
            .firstOrNull { image ->
                image.name == navigationVisualImageName &&
                    image.trackingState == TrackingState.TRACKING &&
                    image.trackingMethod ==
                        AugmentedImage.TrackingMethod.FULL_TRACKING
            }
            ?: run {
                resetVisualAnchorSamples()
                return false
            }

        val imagePose = target.centerPose
        val position = imagePose.translation

        // ARCore Augmented Images lie in their local X/Z plane. Local +Y is
        // the image normal. Flip it, if necessary, so "forward" always points
        // out of the poster toward the person currently scanning it.
        var normal = imagePose.getTransformedAxis(1, 1f)
        val toCameraX = currentPose.tx() - position[0]
        val toCameraY = currentPose.ty() - position[1]
        val toCameraZ = currentPose.tz() - position[2]
        val facingDot =
            normal[0] * toCameraX +
                normal[1] * toCameraY +
                normal[2] * toCameraZ
        if (facingDot < 0f) {
            normal = floatArrayOf(-normal[0], -normal[1], -normal[2])
        }

        val horizontalLength = sqrt(
            normal[0] * normal[0] + normal[2] * normal[2],
        )
        if (horizontalLength < 0.35f) {
            resetVisualAnchorSamples()
            setNavigationHud(
                "QR detected, but it is not vertical enough for reliable " +
                    "horizontal orientation. Mount/hold it upright.",
            )
            return false
        }

        val forwardX = normal[0] / horizontalLength
        val forwardZ = normal[2] / horizontalLength

        navigationVisualSampleCount++
        navigationVisualPositionX += position[0]
        navigationVisualPositionZ += position[2]
        navigationVisualForwardX += forwardX
        navigationVisualForwardZ += forwardZ

        if (navigationVisualSampleCount < navigationVisualSamplesRequired) {
            setNavigationHud(
                "QR DETECTED — hold steady " +
                    "$navigationVisualSampleCount/$navigationVisualSamplesRequired",
            )
            return false
        }

        val sampleCount = navigationVisualSampleCount.toFloat()
        val averageX = navigationVisualPositionX / sampleCount
        val averageZ = navigationVisualPositionZ / sampleCount
        var averageForwardX = navigationVisualForwardX / sampleCount
        var averageForwardZ = navigationVisualForwardZ / sampleCount
        val forwardLength = sqrt(
            averageForwardX * averageForwardX +
                averageForwardZ * averageForwardZ,
        )
        if (forwardLength < 0.20f) {
            resetVisualAnchorSamples()
            return false
        }
        averageForwardX /= forwardLength
        averageForwardZ /= forwardLength

        val routeForward = rotateHorizontalHeading(
            x = averageForwardX,
            z = averageForwardZ,
            degreesClockwise = navigationVisualRouteOffsetDegrees,
        )

        val anchorPose = horizontalPoseFromForward(
            position = floatArrayOf(
                averageX,
                currentPose.ty(),
                averageZ,
            ),
            forwardX = routeForward[0],
            forwardZ = routeForward[1],
        )

        releaseNavigationAnchor()
        navigationWorldAnchor = activeSession.createAnchor(anchorPose)

        // Flutter expressed route points in a frame whose +forward axis is
        // the verified venue heading of this QR's outward normal.
        navigationForwardX = 0f
        navigationForwardZ = -1f
        navigationRightX = 1f
        navigationRightZ = 0f
        navigationAligned = true
        navigationVisualAnchorEnabled = false
        resetNavigationCalibration()
        resetNavigationContinuity()
        navigationLastAcceptedPosition = currentPose.translation.copyOf()

        val local = navigationLocalPosition(currentPose)
        activeRouteIndex = nearestNavigationPointIndex(local)

        setNavigationAlignedUi()
        setNavigationHud(
            "VISUAL QR LOCKED: ${navigationVisualAnchorLabel.ifBlank { navigationStartLabel }}\n" +
                "Position + direction measured from the physical marker.",
        )
        emitStatus("VISUAL_ANCHOR_LOCKED")
        resetVisualAnchorSamples()
        return true
    }

    private fun rotateHorizontalHeading(
        x: Float,
        z: Float,
        degreesClockwise: Float,
    ): FloatArray {
        val radians = Math.toRadians(degreesClockwise.toDouble())
        val c = kotlin.math.cos(radians).toFloat()
        val sn = kotlin.math.sin(radians).toFloat()
        return floatArrayOf(
            x * c - z * sn,
            x * sn + z * c,
        )
    }

    private fun horizontalPoseFromForward(
        position: FloatArray,
        forwardX: Float,
        forwardZ: Float,
    ): Pose {
        val yaw = atan2(-forwardX, -forwardZ)
        val half = yaw / 2f
        return Pose(
            position.copyOf(),
            floatArrayOf(0f, sin(half), 0f, cos(half)),
        )
    }

    private data class CalibrationFit(
        val forwardX: Float,
        val forwardZ: Float,
        val displacementMeters: Float,
        val pathMeters: Float,
        val straightness: Float,
        val lateralRmsMeters: Float,
        val sampleCount: Int,
    )

    /**
     * One-tap manual heading lock at a user-confirmed real-world point.
     * No movement-based calibration is needed, but this is NOT an independently
     * verified 6DoF location: pose/heading quality depend on user placement.
     */
    private fun completeOneTapHeadingAlignment(cameraPose: Pose) {
        val activeSession = session ?: run {
            setNavigationHud("ARCore session is not ready. Keep the camera steady.")
            return
        }
        if (navigationPoints.size < 2) {
            setNavigationHud("This floor has no walkable AR route.")
            return
        }
        resetNavigationCalibration()
        releaseNavigationAnchor()
        // horizontalAnchorPose's local -Z is the phone's facing direction.
        // The Flutter route's local forward axis also uses local -Z.
        val alignedPose = horizontalAnchorPose(cameraPose)
        navigationWorldAnchor = activeSession.createAnchor(alignedPose)
        navigationForwardX = 0f
        navigationForwardZ = -1f
        navigationRightX = 1f
        navigationRightZ = 0f
        navigationAligned = true
        activeRouteIndex = 1
        resetNavigationContinuity()
        navigationLastAcceptedPosition = cameraPose.translation.copyOf()
        setNavigationAlignedUi()
        setNavigationHud(
            "MANUAL HEADING — start assumed at $navigationStartLabel. " +
                "Route faces where the phone pointed. Verify the first " +
                "corridor against the actual building. If arrows disagree, " +
                "stop and tap RE-ALIGN. No 2 m walk required.",
        )
        emitStatus("MANUAL_HEADING_LOCKED")
    }

    private fun captureNavigationCalibrationStart(pose: Pose) {
        resetNavigationCalibration()
        releaseNavigationAnchor()

        val activeSession = session ?: run {
            setNavigationHud("ARCore session is not ready. Try again.")
            return
        }

        val anchorPose = horizontalAnchorPose(pose)
        val anchor = activeSession.createAnchor(anchorPose)
        navigationWorldAnchor = anchor

        val start = floatArrayOf(0f, 0f, 0f)
        navigationCalibrationStart = start
        navigationCalibrationSamples.add(start.copyOf())
        navigationCalibrationLastSample = start.copyOf()

        mainHandler.post {
            navigationAlignButton?.apply {
                text = "WALK 2.0 M"
                isEnabled = false
                alpha = 0.55f
            }
        }

        setNavigationHud(
            (
                if (navigationAnchorLocalized) {
                    "Anchor fixed: $navigationStartLabel. "
                } else {
                    "Start fixed here. "
                }
            ) +
                "Walk naturally along the first real route for about 2–3 m. " +
                "Small hand wobble is fine; do not deliberately curve or turn yet.",
        )
    }

    private fun updateNavigationCalibrationProgress(
        currentPose: Pose,
        timestampNanos: Long,
    ) {
        val start = navigationCalibrationStart ?: return
        val localTranslation = navigationAnchorLocalPoint(currentPose.translation)
            ?: return
        appendNavigationCalibrationSample(localTranslation)

        val dx = localTranslation[0] - start[0]
        val dz = localTranslation[2] - start[2]
        val displacement = sqrt(dx * dx + dz * dz)

        val ready =
            displacement >= navigationCalibrationMinMeters &&
                navigationCalibrationSamples.size >= navigationCalibrationMinSamples

        if (ready != navigationCalibrationReady) {
            navigationCalibrationReady = ready
            mainHandler.post {
                navigationAlignButton?.apply {
                    isEnabled = ready
                    alpha = if (ready) 1f else 0.55f
                    text = if (ready) "LOCK DIRECTION" else "WALK 2.0 M"
                }
            }
        }

        if (timestampNanos - lastHudNanos < 160_000_000L) return
        lastHudNanos = timestampNanos

        val fit = navigationCalibrationFit()
        if (ready && fit != null) {
            setNavigationHud(
                "Direction sample: ${"%.1f".format(fit.displacementMeters)} m • " +
                    "${(fit.straightness * 100f).toInt()}% straight\\n" +
                    "Tap LOCK DIRECTION to validate and start guidance.",
            )
        } else {
            val remaining =
                (navigationCalibrationMinMeters - displacement).coerceAtLeast(0f)
            setNavigationHud(
                "Start fixed. Walk ${"%.1f".format(remaining)} m more " +
                    "along the first real route.",
            )
        }
    }

    private fun appendNavigationCalibrationSample(translation: FloatArray) {
        val last = navigationCalibrationLastSample
        if (last == null) {
            navigationCalibrationSamples.add(translation.copyOf())
            navigationCalibrationLastSample = translation.copyOf()
            return
        }

        val dx = translation[0] - last[0]
        val dz = translation[2] - last[2]
        val step = sqrt(dx * dx + dz * dz)

        // Ignore sub-centimeter pose noise while still keeping enough samples
        // for a stable line fit.
        if (step < 0.025f) return

        navigationCalibrationPathMeters += step
        navigationCalibrationSamples.add(translation.copyOf())
        navigationCalibrationLastSample = translation.copyOf()
    }

    private fun navigationCalibrationFit(): CalibrationFit? {
        val samples = navigationCalibrationSamples
        if (samples.size < 2) return null

        val start = samples.first()
        val end = samples.last()
        val endDx = end[0] - start[0]
        val endDz = end[2] - start[2]
        val displacement = sqrt(endDx * endDx + endDz * endDz)
        if (displacement < 0.0001f) return null

        var meanX = 0f
        var meanZ = 0f
        for (sample in samples) {
            meanX += sample[0]
            meanZ += sample[2]
        }
        meanX /= samples.size.toFloat()
        meanZ /= samples.size.toFloat()

        var covXX = 0f
        var covXZ = 0f
        var covZZ = 0f
        for (sample in samples) {
            val x = sample[0] - meanX
            val z = sample[2] - meanZ
            covXX += x * x
            covXZ += x * z
            covZZ += z * z
        }

        var angle = 0.5f * atan2(2f * covXZ, covXX - covZZ)
        var forwardX = cos(angle)
        var forwardZ = sin(angle)

        // PCA axis has no sign. Orient it from the physical calibration start
        // toward the end of the walk.
        if (forwardX * endDx + forwardZ * endDz < 0f) {
            forwardX = -forwardX
            forwardZ = -forwardZ
        }

        var lateralSquared = 0f
        for (sample in samples) {
            val dx = sample[0] - start[0]
            val dz = sample[2] - start[2]
            val lateral = dx * (-forwardZ) + dz * forwardX
            lateralSquared += lateral * lateral
        }

        val lateralRms = sqrt(lateralSquared / samples.size.toFloat())
        val path = navigationCalibrationPathMeters.coerceAtLeast(displacement)
        val straightness = (displacement / path).coerceIn(0f, 1f)

        return CalibrationFit(
            forwardX = forwardX,
            forwardZ = forwardZ,
            displacementMeters = displacement,
            pathMeters = path,
            straightness = straightness,
            lateralRmsMeters = lateralRms,
            sampleCount = samples.size,
        )
    }

    private fun completeNavigationCalibration(pose: Pose) {
        val localTranslation = navigationAnchorLocalPoint(pose.translation)
            ?: return
        appendNavigationCalibrationSample(localTranslation)

        val fit = navigationCalibrationFit()
        if (fit == null ||
            fit.displacementMeters < navigationCalibrationMinMeters ||
            fit.sampleCount < navigationCalibrationMinSamples
        ) {
            navigationCalibrationReady = false
            return
        }

        if (fit.straightness < navigationCalibrationMinStraightness ||
            fit.lateralRmsMeters > navigationCalibrationMaxLateralRmsMeters
        ) {
            rejectNavigationCalibration(fit)
            return
        }

        navigationCalibrationStart ?: return
        navigationForwardX = fit.forwardX
        navigationForwardZ = fit.forwardZ
        navigationRightX = -navigationForwardZ
        navigationRightZ = navigationForwardX
        navigationAligned = true
        navigationCalibrationReady = false

        // Transform is now locked. Navigation progress may move forward, but
        // these origin/basis values are not silently recomputed.
        resetNavigationContinuity()
        navigationLastAcceptedPosition = pose.translation.copyOf()

        // The user has already walked part of the route while calibrating.
        // Start progress at the nearest recorded route coordinate instead of
        // sending them backwards to the first dense sample.
        val local = navigationLocalPosition(pose)
        activeRouteIndex = nearestNavigationPointIndex(local)

        setNavigationAlignedUi()
        setNavigationHud(
            (
                if (navigationAnchorLocalized) {
                    "Location locked: $navigationStartLabel"
                } else {
                    "Manual alignment locked"
                }
            ) +
                " • ${"%.1f".format(fit.displacementMeters)} m sample • " +
                "${(fit.straightness * 100f).toInt()}% straight.\\n" +
                "ARCore anchor locked. Follow the green target.",
        )
    }

    private fun rejectNavigationCalibration(fit: CalibrationFit) {
        resetNavigationCalibration()
        releaseNavigationAnchor()
        navigationAligned = false

        mainHandler.post {
            navigationQuickAlignButton?.visibility = View.VISIBLE
            navigationAlignButton?.apply {
                visibility = android.view.View.VISIBLE
                isEnabled = true
                alpha = 1f
                text = if (navigationAnchorLocalized) {
                    "SET QR POSITION"
                } else {
                    "SET START"
                }
            }
        }

        setNavigationArrowVisible(false)
        setNavigationHud(
            "CALIBRATION REJECTED — route sample was curved/unstable " +
                "(${"%.0f".format(fit.straightness * 100f)}% straight, " +
                "${"%.2f".format(fit.lateralRmsMeters)} m lateral RMS).\\n" +
                "Return to the exact anchor/start and try again.",
        )
        emitStatus("CALIBRATION_REJECTED")
    }

    private fun resetNavigationCalibration() {
        navigationCalibrationStart = null
        navigationCalibrationReady = false
        navigationCalibrationSamples.clear()
        navigationCalibrationPathMeters = 0f
        navigationCalibrationLastSample = null
    }

    private fun resetNavigationContinuity() {
        routeWindow?.reset()
        lastProgressLog = 0L
        navigationTrackingLost = false
        navigationTrackingLostAtNanos = 0L
        navigationPositionUncertain = false
        navigationLastAcceptedPosition = null
        navigationLastAcceptedTimestampNanos = 0L
        navigationRejectedJumpCount = 0
        navigationRouteMismatchSinceNanos = 0L
    }

    private fun handleNavigationTrackingRecovery(
        currentPose: Pose,
        timestampNanos: Long,
    ): Boolean {
        navigationTrackingLost = false

        if (!navigationAligned) {
            navigationTrackingLostAtNanos = 0L

            if (navigationCalibrationStart != null) {
                resetNavigationCalibration()
                releaseNavigationAnchor()
                mainHandler.post {
                    navigationAlignButton?.apply {
                        visibility = android.view.View.VISIBLE
                        isEnabled = true
                        alpha = 1f
                        text = if (navigationAnchorLocalized) {
                            "SET QR POSITION"
                        } else {
                            "SET START"
                        }
                    }
                }
                setNavigationHud(
                    "Tracking recovered, but calibration was interrupted. " +
                        "Return to the exact anchor/start and calibrate again.",
                )
                emitStatus("CALIBRATION_RESET")
                return false
            }

            emitTrackingState("TRACKING")
            return true
        }

        val previous = navigationLastAcceptedPosition
        if (previous == null) {
            navigationTrackingLostAtNanos = 0L
            navigationLastAcceptedPosition = currentPose.translation.copyOf()
            navigationLastAcceptedTimestampNanos = timestampNanos
            emitTrackingState("TRACKING")
            return true
        }

        val translation = currentPose.translation
        val dx = translation[0] - previous[0]
        val dz = translation[2] - previous[2]
        val dy = if (navigationHeightAware)
            translation[1] - previous[1] else 0f
        val jump = sqrt(dx * dx + dy * dy + dz * dz)

        navigationTrackingLostAtNanos = 0L

        if (jump > navigationRecoveryMaxJumpMeters) {
            navigationPositionUncertain = true
            showNavigationPositionUncertain(
                "ARCore recovered ${"%.1f".format(jump)} m away from the last " +
                    "trusted pose. The venue transform was NOT moved.",
            )
            emitStatus("POSITION_UNCERTAIN")
            return false
        }

        navigationLastAcceptedPosition = translation.copyOf()
        navigationLastAcceptedTimestampNanos = timestampNanos
        navigationRejectedJumpCount = 0
        emitTrackingState("TRACKING")
        setNavigationHud(
            "Tracking recovered. Transform stayed locked; continue walking.",
        )
        return true
    }

    private fun acceptNavigationPose(
        currentPose: Pose,
        timestampNanos: Long,
    ): Boolean {
        val previous = navigationLastAcceptedPosition
        if (previous == null || navigationLastAcceptedTimestampNanos == 0L) {
            navigationLastAcceptedPosition = currentPose.translation.copyOf()
            navigationLastAcceptedTimestampNanos = timestampNanos
            navigationRejectedJumpCount = 0
            return true
        }

        val dtSeconds =
            ((timestampNanos - navigationLastAcceptedTimestampNanos).coerceAtLeast(1L))
                .toFloat() / 1_000_000_000f

        val translation = currentPose.translation
        val dx = translation[0] - previous[0]
        val dz = translation[2] - previous[2]
        val dy = if (navigationHeightAware)
            translation[1] - previous[1] else 0f
        val jump = sqrt(dx * dx + dy * dy + dz * dz)

        val allowed =
            (navigationJumpBaseMeters +
                navigationMaxPlausibleSpeedMps * dtSeconds)
                .coerceAtMost(2.75f)

        if (jump > allowed) {
            navigationRejectedJumpCount++

            setNavigationArrowVisible(false)
            setNavigationHud(
                "Checking AR position… impossible ${"%.1f".format(jump)} m " +
                    "pose jump rejected (${navigationRejectedJumpCount}/3).",
            )

            if (navigationRejectedJumpCount >= 3) {
                navigationPositionUncertain = true
                showNavigationPositionUncertain(
                    "Repeated ARCore pose jumps were rejected. The route " +
                        "transform was kept locked instead of moving the venue.",
                )
                emitStatus("POSITION_UNCERTAIN")
            }
            return false
        }

        navigationRejectedJumpCount = 0
        navigationLastAcceptedPosition = translation.copyOf()
        navigationLastAcceptedTimestampNanos = timestampNanos
        return true
    }

    private fun showNavigationPositionUncertain(
        detail: String =
            "AR position is no longer trustworthy. Scan a known location QR " +
                "before continuing.",
    ) {
        setNavigationArrowVisible(false)
        mainHandler.post {
            navigationStatusText?.text =
                "POSITION UNCERTAIN — STOP WALKING\n$detail\n" +
                    if (routeScenes.isNotEmpty()) {
                        "Stop and scan a saved checkpoint to restore the route."
                    } else if (navigationOfflineEnabled) {
                        "End AR guidance, return to a known saved start " +
                            "or checkpoint, and relaunch navigation."
                    } else {
                        "Tap SCAN LOCATION to re-localize."
                    }
            navigationReanchorButton?.visibility =
                if (navigationOfflineEnabled && routeScenes.isEmpty()) {
                    android.view.View.GONE
                } else {
                    android.view.View.VISIBLE
                }
        }
    }

    private fun nearestNavigationPointIndex(local: LocalPosition): Int {
        if (navigationPoints.size <= 1) return 1

        var bestIndex = 1
        var bestDistance = Float.MAX_VALUE

        for (i in 1 until navigationPoints.size) {
            val point = navigationPoints[i]
            val dx = point.rightMeters - local.right
            val df = point.forwardMeters - local.forward
            val distance = dx * dx + df * df

            if (distance < bestDistance) {
                bestDistance = distance
                bestIndex = i
            }
        }

        return bestIndex
    }

    private fun clearNavigationFrame() {
        releaseNavigationAnchor()
        navigationRouteWorldY = null
        navigationStartCameraLocalUp = null
        navigationRouteAnchorLocalY = null
        // This also runs during startSession AFTER height-aware mode was
        // selected. Do not disable 3D here: that flattened the stair route.
        navigationFloorVerified = false
        navigationForwardX = 0f
        navigationForwardZ = -1f
        navigationRightX = 1f
        navigationRightZ = 0f
        resetNavigationCalibration()
        resetNavigationContinuity()
    }

    private data class NavigationWorldBasis(
        val forwardX: Float,
        val forwardZ: Float,
        val rightX: Float,
        val rightZ: Float,
    )

    private fun horizontalAnchorPose(cameraPose: Pose): Pose {
        val forward = horizontalForward(cameraPose)
        val yaw = atan2(-forward[0], -forward[2])
        val half = yaw / 2f
        return Pose(
            cameraPose.translation.copyOf(),
            floatArrayOf(0f, sin(half), 0f, cos(half)),
        )
    }

    private fun releaseNavigationAnchor() {
        clearPendingRouteAnchor()
        navigationChunkOffset = floatArrayOf(0f, 0f, 0f)
        navigationChunkRetryAfter = 0L
        try {
            navigationWorldAnchor?.detach()
        } catch (_: Exception) {
        }
        navigationWorldAnchor = null
    }

    /** Recover the same map origin from the current local ARCore anchor.
     * A local anchor is NOT a new physical localization measurement. */
    private fun navigationMapPose(): Pose? {
        val anchor = navigationWorldAnchor ?: return null
        val offset = navigationChunkOffset
        return anchor.pose.compose(Pose.makeTranslation(
            -offset[0], -offset[1], -offset[2],
        ))
    }

    private fun clearPendingRouteAnchor() {
        try { navigationPendingAnchor?.detach() } catch (_: Exception) {}
        navigationPendingAnchor = null
        navigationPendingOffset = null
        navigationPendingSince = 0L
        navigationPendingStableFrames = 0
    }

    /**
     * Re-anchor the local coordinate frame near the current camera after
     * approximately 3 m. The pending anchor must agree with the previous
     * map pose before taking over. No path snapping, pose reset or second
     * scene lock is claimed. Common-mode drift remains possible.
     */
    private fun updateLocalRouteAnchor(
        activeSession: Session, cameraPose: Pose, timestamp: Long,
    ): Boolean {
        val active = navigationWorldAnchor ?: return false
        val mapPose = navigationMapPose() ?: return false
        val distance = vectorDistance(cameraPose.translation, active.pose.translation)
        val pending = navigationPendingAnchor
        val offset = navigationPendingOffset
        if (pending != null && offset != null) {
            if (pending.trackingState == TrackingState.TRACKING) {
                val expected = mapPose.compose(Pose.makeTranslation(
                    offset[0], offset[1], offset[2],
                ))
                val actual = pending.pose
                val positionError = vectorDistance(expected.translation, actual.translation)
                // Compare basis points too; a small origin error alone does
                // not establish that the heading or vertical axis agrees.
                val axisError = listOf(
                    floatArrayOf(3f, 0f, 0f), floatArrayOf(0f, 3f, 0f),
                    floatArrayOf(0f, 0f, 3f),
                ).maxOf { vectorDistance(expected.transformPoint(it), actual.transformPoint(it)) }
                if (positionError <= 0.20f && axisError <= 0.30f) {
                    navigationPendingStableFrames++
                    if (navigationPendingStableFrames >= 3) {
                        navigationWorldAnchor = pending
                        navigationChunkOffset = offset
                        // Transfer ownership before clearing pending state.
                        navigationPendingAnchor = null
                        clearPendingRouteAnchor()
                        try { active.detach() } catch (_: Exception) {}
                        logOfflineDiagnostic("LOCAL_ANCHOR_HANDOFF",
                            "routeIndex=$activeRouteIndex error=$positionError axis=$axisError")
                        return true
                    }
                } else {
                    navigationPendingStableFrames = 0
                }
            } else {
                navigationPendingStableFrames = 0
            }
            if (pending.trackingState == TrackingState.STOPPED ||
                timestamp - navigationPendingSince > 2_000_000_000L) {
                clearPendingRouteAnchor()
                navigationChunkRetryAfter = timestamp + 1_000_000_000L
                logOfflineDiagnostic("LOCAL_ANCHOR_RETRY", "Local anchor did not settle")
            }
        } else if (distance >= 3f && timestamp >= navigationChunkRetryAfter) {
            try {
                val nextOffset = mapPose.inverse().transformPoint(cameraPose.translation)
                val desired = mapPose.compose(Pose.makeTranslation(
                    nextOffset[0], nextOffset[1], nextOffset[2],
                ))
                navigationPendingAnchor = activeSession.createAnchor(desired)
                navigationPendingOffset = nextOffset
                navigationPendingSince = timestamp
                navigationPendingStableFrames = 0
            } catch (_: Exception) {
                clearPendingRouteAnchor()
                navigationChunkRetryAfter = timestamp + 1_000_000_000L
            }
        }
        // Do not keep pretending a distant anchor is a local reference.
        if (distance > 7f) {
            setNavigationArrowVisible(false)
            setNavigationHud("LOCAL TRACKING CHECK — stop and hold the phone steady.")
            return false
        }
        return true
    }

    private fun navigationAnchorLocalPoint(
        worldPoint: FloatArray,
    ): FloatArray? {
        val anchor = navigationWorldAnchor ?: return null
        if (anchor.trackingState == TrackingState.STOPPED) return null
        return navigationMapPose()?.inverse()?.transformPoint(worldPoint)
    }

    private fun navigationWorldBasis(): NavigationWorldBasis {
        val anchor = navigationWorldAnchor
            ?: return NavigationWorldBasis(0f, -1f, 1f, 0f)

        val mapPose = navigationMapPose() ?: anchor.pose
        val forwardWorld = mapPose.rotateVector(
            floatArrayOf(navigationForwardX, 0f, navigationForwardZ),
        )
        val rightWorld = mapPose.rotateVector(
            floatArrayOf(navigationRightX, 0f, navigationRightZ),
        )

        fun horizontalize(vector: FloatArray): FloatArray {
            val length = sqrt(vector[0] * vector[0] + vector[2] * vector[2])
            if (length < 0.0001f) return floatArrayOf(0f, 0f, -1f)
            return floatArrayOf(vector[0] / length, 0f, vector[2] / length)
        }

        val forward = horizontalize(forwardWorld)
        val right = horizontalize(rightWorld)
        return NavigationWorldBasis(
            forwardX = forward[0],
            forwardZ = forward[2],
            rightX = right[0],
            rightZ = right[2],
        )
    }

    // Pose height relative to the phone's successful entrance lock. This
    // follows the user's ascent without requiring a new GPS/floor anchor.
    private fun navigationUserMeasuredUp(local: LocalPosition): Float {
        if (!navigationHeightAware || navigationPoints.isEmpty()) return 0f
        val zero = navigationStartCameraLocalUp ?: local.up
        return navigationPoints.first().upMeters + local.up - zero
    }

    private fun navigationUserWorldPoint(local: LocalPosition): FloatArray {
        val anchor = navigationWorldAnchor
            ?: return floatArrayOf(0f, -1.10f, 0f)
        val mapPose = navigationMapPose() ?: anchor.pose
        val routeLocalHeight = navigationRouteAnchorLocalY
            ?: navigationRouteWorldY?.let { it - mapPose.ty() }
            ?: -1.10f
        val userHeight = if (navigationHeightAware) {
            navigationUserMeasuredUp(local) - navigationPoints.first().upMeters
        } else 0f
        val anchorLocal = floatArrayOf(
            navigationRightX * local.right +
                navigationForwardX * local.forward,
            routeLocalHeight + userHeight,
            navigationRightZ * local.right +
                navigationForwardZ * local.forward,
        )
        return mapPose.transformPoint(anchorLocal)
    }
    private fun trackingLocalPosition(pose: Pose): LocalPosition {
        val origin = trackingOriginPosition ?: pose.translation
        return localPosition(
            pose = pose,
            origin = origin,
            forwardX = trackingForwardX,
            forwardZ = trackingForwardZ,
            rightX = trackingRightX,
            rightZ = trackingRightZ,
        )
    }

    private fun navigationLocalPosition(pose: Pose): LocalPosition {
        val anchorLocal = navigationAnchorLocalPoint(pose.translation)
            ?: return LocalPosition(0f, 0f, 0f)

        return LocalPosition(
            right =
                anchorLocal[0] * navigationRightX +
                    anchorLocal[2] * navigationRightZ,
            up = anchorLocal[1],
            forward =
                anchorLocal[0] * navigationForwardX +
                    anchorLocal[2] * navigationForwardZ,
        )
    }

    private fun localPosition(
        pose: Pose,
        origin: FloatArray,
        forwardX: Float,
        forwardZ: Float,
        rightX: Float,
        rightZ: Float,
    ): LocalPosition {
        val translation = pose.translation
        val dx = translation[0] - origin[0]
        val dy = translation[1] - origin[1]
        val dz = translation[2] - origin[2]

        return LocalPosition(
            right = dx * rightX + dz * rightZ,
            up = dy,
            forward = dx * forwardX + dz * forwardZ,
        )
    }

    private fun relativeHeadingRadians(
        pose: Pose,
        originForwardX: Float,
        originForwardZ: Float,
        originRightX: Float,
        originRightZ: Float,
    ): Float {
        val currentForward = horizontalForward(pose)
        val forwardComponent =
            currentForward[0] * originForwardX +
                currentForward[2] * originForwardZ
        val rightComponent =
            currentForward[0] * originRightX +
                currentForward[2] * originRightZ

        return atan2(rightComponent, forwardComponent)
    }

    private fun emitHorizontalPose(
        currentPose: Pose,
        local: LocalPosition,
        timestampNanos: Long,
        originForwardX: Float,
        originForwardZ: Float,
        originRightX: Float,
        originRightZ: Float,
    ) {
        if (timestampNanos - lastEmitNanos < 50_000_000L) return
        lastEmitNanos = timestampNanos

        val yaw = relativeHeadingRadians(
            pose = currentPose,
            originForwardX = originForwardX,
            originForwardZ = originForwardZ,
            originRightX = originRightX,
            originRightZ = originRightZ,
        )

        // Emit a yaw-only quaternion. Flutter can visualize facing without
        // inheriting camera pitch/roll, while position stays gravity-horizontal.
        val half = yaw / 2f
        val qy = sin(half)
        val qw = cos(half)
        val horizontal = sqrt(
            local.right * local.right +
                local.forward * local.forward,
        )

        emit(
            mapOf(
                "type" to "pose",
                "tracking" to "TRACKING",
                "timestamp_ns" to timestampNanos,
                "x" to local.right.toDouble(),
                "y" to local.up.toDouble(),
                "z" to (-local.forward).toDouble(),
                "forward" to local.forward.toDouble(),
                "horizontal_distance" to horizontal.toDouble(),
                "qx" to 0.0,
                "qy" to qy.toDouble(),
                "qz" to 0.0,
                "qw" to qw.toDouble(),
            ),
        )
    }

    private fun routeSegmentDistance(
        right: Float,
        forward: Float,
        userUp: Float,
        from: RoutePoint,
        to: RoutePoint,
    ): Float {
        val dx = to.rightMeters - from.rightMeters
        val df = to.forwardMeters - from.forwardMeters
        val du = if (navigationHeightAware) to.upMeters - from.upMeters else 0f
        val squared = dx * dx + df * df + du * du
        val ux = right - from.rightMeters
        val uf = forward - from.forwardMeters
        val uu = if (navigationHeightAware) userUp - from.upMeters else 0f
        if (squared < 0.000001f) {
            return sqrt(ux * ux + uf * uf + uu * uu)
        }
        val t = ((ux * dx + uf * df + uu * du) / squared).coerceIn(0f, 1f)
        val ex = ux - t * dx
        val ef = uf - t * df
        val eu = uu - t * du
        return sqrt(ex * ex + ef * ef + eu * eu)
    }

    private fun routeDistance(a: RoutePoint, b: RoutePoint): Float {
        val dx = b.rightMeters - a.rightMeters
        val df = b.forwardMeters - a.forwardMeters
        val du = if (navigationHeightAware) b.upMeters - a.upMeters else 0f
        return sqrt(dx * dx + df * df + du * du)
    }

    /**
     * Fail CLOSED when the user's estimate is consistently no longer
     * compatible with the recorded route. Never report a 470m "remaining"
     * route while pointing 150m behind to a waypoint that cannot advance.
     * This detects disagreement; it does NOT prove whether mapping,
     * start localization, or later ARCore tracking caused the mismatch.
     */
    private fun navigationRouteMismatch(
        local: LocalPosition,
        nextDistance: Float,
        timestampNanos: Long,
    ): Boolean {
        if (navigationPoints.size < 2) return false
        val currentIndex = activeRouteIndex.coerceIn(
            1, navigationPoints.lastIndex)
        val userUp = navigationUserMeasuredUp(local)
        val currentSegmentDistance = routeSegmentDistance(
            local.right,
            local.forward,
            userUp,
            navigationPoints[currentIndex - 1],
            navigationPoints[currentIndex],
        )
        var nearestPathDistance = currentSegmentDistance
        // The active segment already proves proximity on normal frames.
        if (navigationHeightAware && currentSegmentDistance <= 1.25f) {
            navigationRouteMismatchSinceNanos = 0L
            return false
        }
        for (i in 1 until navigationPoints.size) {
            val distance = routeSegmentDistance(
                local.right,
                local.forward,
                userUp,
                navigationPoints[i - 1],
                navigationPoints[i],
            )
            if (distance < nearestPathDistance) {
                nearestPathDistance = distance
            }
        }
        // The old 6m/12m and 4m/18m gates ignored metre-scale errors
        // in narrow indoor corridors. Hide suspect 3D guidance immediately.
        val clearlyOffRoute = if (navigationHeightAware)
            nearestPathDistance > 1.25f else
            nearestPathDistance > 6f && nextDistance > 12f
        val progressStuck = if (navigationHeightAware)
            currentSegmentDistance > 1.8f else
            currentSegmentDistance > 4f && nextDistance > 18f
        if (!clearlyOffRoute && !progressStuck) {
            navigationRouteMismatchSinceNanos = 0L
            return false
        }
        if (navigationRouteMismatchSinceNanos == 0L) {
            navigationRouteMismatchSinceNanos = timestampNanos
            logOfflineDiagnostic("POSITION_CHECK",
                "next=$currentIndex activeError=$currentSegmentDistance nearest=$nearestPathDistance userUp=$userUp")
        }
        val hold = if (navigationHeightAware) 2_000_000_000L
            else navigationRouteMismatchHoldNanos
        if (timestampNanos - navigationRouteMismatchSinceNanos < hold) {
            if (navigationHeightAware) {
                setNavigationArrowVisible(false)
                setNavigationHud("POSITION CHECK — route hidden. Stop and hold the camera steady.")
                return true
            }
            return false
        }
        navigationPositionUncertain = true
        setNavigationArrowVisible(false)
        logOfflineDiagnostic(
            "ROUTE_PROGRESS_MISMATCH",
            "nextTargetMeters=" +
                String.format(java.util.Locale.US, "%.1f", nextDistance) +
                " currentSegmentErrorMeters=" +
                String.format(java.util.Locale.US, "%.1f",
                    currentSegmentDistance) +
                " nearestRouteErrorMeters=" +
                String.format(java.util.Locale.US, "%.1f",
                    nearestPathDistance) +
                " nextIndex=$activeRouteIndex",
        )
        showNavigationPositionUncertain(
            "Your position no longer matches this part of the path.",
        )
        emitStatus("ROUTE_PROGRESS_MISMATCH")
        return true
    }

    private fun updateNavigationProgress(
        match: RouteWindow.Match?,
        currentPose: Pose,
        local: LocalPosition,
        worldPoints: List<FloatArray>,
        timestampNanos: Long,
    ) {
        if (navigationPoints.isEmpty() || worldPoints.isEmpty()) return

        val userUp = navigationUserMeasuredUp(local)
        if (match != null) {
            // Resolve a rounded turn BEFORE testing disagreement. The old
            // order could permanently hold the target behind the visitor.
            val old = activeRouteIndex
            activeRouteIndex = match.index
            val target = navigationPoints[activeRouteIndex]
            val next = vectorDistance(
                floatArrayOf(local.right, userUp, local.forward),
                floatArrayOf(target.rightMeters, target.upMeters, target.forwardMeters))
            if (navigationRouteMismatch(local, next, timestampNanos)) return
            if (timestampNanos - lastProgressLog >= 1_000_000_000L || old != match.index) {
                lastProgressLog = timestampNanos
                logOfflineDiagnostic(if (old == match.index) "PROGRESS" else "SEGMENT",
                    "index=$old->${match.index} fraction=${match.fraction} userUp=$userUp " +
                        "error=${match.error} remaining=${match.remaining} rise=${match.rise}")
            }
        } else {
            // Legacy flat routes retain their original progression rule.
            var advanced = 0
            while (activeRouteIndex < navigationPoints.lastIndex && advanced < 6) {
                val previous = navigationPoints[activeRouteIndex - 1]
                val target = navigationPoints[activeRouteIndex]
                val sx = target.rightMeters - previous.rightMeters
                val sf = target.forwardMeters - previous.forwardMeters
                val squaredLength = sx * sx + sf * sf
                if (squaredLength >= 0.0001f) {
                    val ux = local.right - previous.rightMeters
                    val uf = local.forward - previous.forwardMeters
                    val along = (ux * sx + uf * sf) / squaredLength
                    val clamped = along.coerceIn(0f, 1f)
                    val lx = ux - clamped * sx
                    val lf = uf - clamped * sf
                    if (along < 0.85f || sqrt(lx * lx + lf * lf) > 0.65f) break
                }
                activeRouteIndex++
                advanced++
            }
        }

        // Destination requires actually approaching the final endpoint;
        // do not claim arrival just because an earlier nearby node was passed.
        if (activeRouteIndex == navigationPoints.lastIndex) {
            val end = navigationPoints.last()
            val endX = end.rightMeters - local.right
            val endF = end.forwardMeters - local.forward
            val endU = if (navigationHeightAware) end.upMeters - userUp else 0f
            val distanceToEnd = sqrt(endX * endX + endF * endF + endU * endU)
            val threshold = if (navigationHeightAware) 0.85f else 0.65f
            if (distanceToEnd <= threshold) {
                if (!navigationArrivalShown) {
                    navigationArrivalShown = true
                    setNavigationArrivalUi()
                    emitStatus("ARRIVED")
                }
                return
            }
        }

        val targetPoint = match?.directionTarget(worldPoints) ?: worldPoints[activeRouteIndex]
        val targetAngle = targetAngleDegrees(
            cameraPose = currentPose,
            targetPoint = targetPoint,
        )
        setNavigationArrow(targetAngle)

        if (timestampNanos - lastHudNanos < 160_000_000L) return
        lastHudNanos = timestampNanos

        val target = navigationPoints[activeRouteIndex]
        val dx = target.rightMeters - local.right
        val df = target.forwardMeters - local.forward
        val du = if (navigationHeightAware) target.upMeters - userUp else 0f
        val nextDistance = sqrt(dx * dx + df * df + du * du)

        if (!navigationHeightAware && navigationRouteMismatch(
            local = local,
            nextDistance = nextDistance,
            timestampNanos = timestampNanos,
        )) {
            return
        }

        var remaining = match?.remaining ?: nextDistance
        if (match == null) {
            for (i in activeRouteIndex until navigationPoints.lastIndex) {
                val a = navigationPoints[i]
                val b = navigationPoints[i + 1]
                remaining += routeDistance(a, b)
            }
        }

        val nextLabel = if (target.semantic && target.label != "Recorded path") {
            target.label
        } else {
            "next route point"
        }

        val direction = when {
            targetAngle > 150f || targetAngle < -150f -> "behind"
            targetAngle > 18f -> "${targetAngle.toInt()}° right"
            targetAngle < -18f -> "${(-targetAngle).toInt()}° left"
            else -> "ahead"
        }

        val heightHint = if (navigationHeightAware) {
            val vertical = match?.rise ?: (target.upMeters - userUp)
            // Floor labels may be placed at the TOP of a staircase. Show
            // the approaching floor, not "ASCEND TO Floor 1" while on stairs.
            val currentLabelFloor = navigationPoints[
                (activeRouteIndex - 1).coerceAtLeast(0)
            ].floor
            val nextLabelFloor = navigationPoints
                .drop(activeRouteIndex)
                .firstOrNull { it.floor != currentLabelFloor }?.floor
                ?: target.floor
            val level = if (nextLabelFloor < 0) {
                "Basement ${-nextLabelFloor}"
            } else "Floor $nextLabelFloor"
            when {
                vertical > 0.65f -> "Path climbs • toward $level"
                vertical < -0.65f -> "Path descends • toward $level"
                else -> "Approaching $level"
            }
        } else ""
        if (match != null) {
            setNavigationHud("$heightHint\nFollow the blue path • $direction\n" +
                "Remaining: ${"%.1f".format(remaining)} m")
            return
        }
        setNavigationHud(
                "Next: $nextLabel • ${"%.1f".format(nextDistance)} m • $direction\n" +
                "Remaining: ${"%.1f".format(remaining)} m",
        )
    }

    private fun targetAngleDegrees(
        cameraPose: Pose,
        targetPoint: FloatArray,
    ): Float {
        val cameraPosition = cameraPose.translation
        val dx = targetPoint[0] - cameraPosition[0]
        val dz = targetPoint[2] - cameraPosition[2]
        val targetLength = sqrt(dx * dx + dz * dz)
        if (targetLength < 0.0001f) return 0f

        val tx = dx / targetLength
        val tz = dz / targetLength

        val cameraForward = horizontalForward(cameraPose)
        val fx = cameraForward[0]
        val fz = cameraForward[2]
        val rx = -fz
        val rz = fx

        val forwardComponent = tx * fx + tz * fz
        val rightComponent = tx * rx + tz * rz

        return (
            atan2(rightComponent, forwardComponent) *
                180.0 /
                Math.PI
            ).toFloat()
    }

    private fun findTrackedNavigationFloor(
        activeSession: Session,
        cameraPose: Pose,
    ): Float? {
        val cameraY = cameraPose.ty()
        val cameraX = cameraPose.tx()
        val cameraZ = cameraPose.tz()
        var bestHeight: Float? = null
        var bestScore = Float.POSITIVE_INFINITY

        for (plane in activeSession.getAllTrackables(Plane::class.java)) {
            if (plane.trackingState != TrackingState.TRACKING ||
                plane.type != Plane.Type.HORIZONTAL_UPWARD_FACING ||
                plane.subsumedBy != null
            ) continue

            val surfaceY = plane.centerPose.ty()
            val cameraHeight = cameraY - surfaceY
            if (cameraHeight < 0.70f || cameraHeight > 2.20f) continue
            val belowCamera = Pose.makeTranslation(
                cameraX, surfaceY, cameraZ,
            )
            if (!plane.isPoseInPolygon(belowCamera)) continue

            // Prefer the most plausible standing eye-level camera height.
            val score = kotlin.math.abs(cameraHeight - 1.45f)
            if (score < bestScore) {
                bestScore = score
                bestHeight = surfaceY + 0.025f
            }
        }
        return bestHeight
    }

    private fun routeWorldPoints(): List<FloatArray> {
        val anchor = navigationWorldAnchor ?: return emptyList()
        if (anchor.trackingState != TrackingState.TRACKING) return emptyList()

        val anchorPose = navigationMapPose() ?: return emptyList()
        val routeLocalHeight = navigationRouteAnchorLocalY
            ?: navigationRouteWorldY?.let { it - anchorPose.ty() }
            ?: -1.10f
        val startUp = navigationPoints.firstOrNull()?.upMeters ?: 0f
        return navigationPoints.map { point ->
            val anchorLocal = floatArrayOf(
                navigationRightX * point.rightMeters +
                    navigationForwardX * point.forwardMeters,
                routeLocalHeight +
                    (if (navigationHeightAware) point.upMeters - startUp else 0f),
                navigationRightZ * point.rightMeters +
                    navigationForwardZ * point.forwardMeters,
            )
            anchorPose.transformPoint(anchorLocal)
        }
    }

    private fun createMappingVisualOverlay(glView: GLSurfaceView) {
        val overlay = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
        }

        overlay.addView(
            glView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val topCard = TextView(activity).apply {
            text = "MAP START QR\n${mappingVisualAnchorLabel.ifBlank { "Entrance" }}"
            setTextColor(Color.WHITE)
            textSize = 17f
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = roundedBackground(0xB8000000.toInt(), dp(18).toFloat())
        }
        overlay.addView(
            topCard,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.TOP
                setMargins(dp(72), dp(38), dp(24), 0)
            },
        )

        val target = TextView(activity).apply {
            text = "□"
            textSize = 82f
            gravity = Gravity.CENTER
            setTextColor(0xFF3DDC97.toInt())
        }
        overlay.addView(
            target,
            FrameLayout.LayoutParams(dp(130), dp(130)).apply {
                gravity = Gravity.CENTER
            },
        )

        val closeButton = Button(activity).apply {
            text = "×"
            textSize = 24f
            setTextColor(Color.WHITE)
            background = roundedBackground(0xB8000000.toInt(), dp(28).toFloat())
            setOnClickListener {
                emitStatus("MAPPING_QR_SCAN_CANCELLED")
                mainHandler.post { stop() }
            }
        }
        overlay.addView(
            closeButton,
            FrameLayout.LayoutParams(dp(52), dp(52)).apply {
                gravity = Gravity.TOP or Gravity.START
                setMargins(dp(14), dp(38), 0, 0)
            },
        )

        val status = TextView(activity).apply {
            text =
                "LOOK FOR START QR — point at the upright 16 cm " +
                    "${mappingVisualAnchorLabel.ifBlank { "entrance" }} QR and hold steady."
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBackground(0xB8000000.toInt(), dp(18).toFloat())
        }
        mappingVisualStatusText = status
        mappingVisualLastHudText = status.text.toString()
        overlay.addView(
            status,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(dp(24), 0, dp(24), dp(54))
            },
        )

        activity.addContentView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        mappingVisualOverlay = overlay
    }

    private fun finishMappingVisualOverlay() {
        mainHandler.post {
            val overlay = mappingVisualOverlay
            val glView = surfaceView
            mappingVisualOverlay = null
            mappingVisualStatusText = null
            mappingVisualLastHudText = null

            if (overlay != null && glView != null) {
                (glView.parent as? ViewGroup)?.removeView(glView)
                (overlay.parent as? ViewGroup)?.removeView(overlay)
                activity.addContentView(
                    glView,
                    FrameLayout.LayoutParams(2, 2).apply {
                        gravity = Gravity.BOTTOM or Gravity.END
                    },
                )
            }
        }
    }
    private fun createNavigationOverlay(glView: GLSurfaceView) {
        val overlay = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
        }

        overlay.addView(
            glView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val topCard = TextView(activity).apply {
            text = when {
                regularEntranceSearch -> "AR GUIDE\nAny saved entrance → $navigationDestination"
                findMe != null -> "FIND ME\nTo $navigationDestination"
                else -> "AR GUIDE\n$navigationStartLabel → $navigationDestination"
            }
            setTextColor(Color.WHITE)
            textSize = 17f
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = roundedBackground(0xB8000000.toInt(), dp(18).toFloat())
        }
        guideTitle = topCard
        overlay.addView(
            topCard,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.TOP
                setMargins(dp(72), dp(38), dp(24), 0)
            },
        )

        val targetArrow = TextView(activity).apply {
            text = "▲"
            textSize = 48f
            gravity = Gravity.CENTER
            setTextColor(0xFF3DDC97.toInt())
            alpha = 0f
            background = roundedBackground(
                0x99000000.toInt(),
                dp(36).toFloat(),
            )
        }
        navigationArrowText = targetArrow
        overlay.addView(
            targetArrow,
            FrameLayout.LayoutParams(dp(82), dp(82)).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                setMargins(0, dp(154), 0, 0)
            },
        )

        val closeButton = Button(activity).apply {
            text = "×"
            textSize = 24f
            setTextColor(Color.WHITE)
            background = roundedBackground(0xB8000000.toInt(), dp(28).toFloat())
            setOnClickListener {
                emitStatus("NAV_CLOSED")
                mainHandler.post {
                    onNavigationClosed?.invoke() ?: stop()
                }
            }
        }
        overlay.addView(
            closeButton,
            FrameLayout.LayoutParams(dp(52), dp(52)).apply {
                gravity = Gravity.TOP or Gravity.START
                setMargins(dp(14), dp(38), 0, 0)
            },
        )

        val statusText = TextView(activity).apply {
            text = when {
                findMe != null -> "Aim at a saved doorway or sign and slide your phone slightly."
                navigationScanner != null -> "Match the photo. Move your phone slightly sideways."
                navigationOfflineEnabled ->
                    "OFFLINE START SEARCH\nLook around the mapped entrance and " +
                        "aim at the same detailed door/sign/wall area saved during mapping."
                navigationVisualAnchorEnabled ->
                    "VISUAL LOCALIZATION\nPoint the camera at the upright " +
                        "16 cm $navigationVisualAnchorLabel QR and hold steady."
                navigationVisualSetupWarning != null ->
                    navigationVisualSetupWarning
                navigationAnchorLocalized ->
                    "Legacy location anchor: $navigationStartLabel\n" +
                        "Visual orientation is unavailable; use manual alignment."
                else ->
                    "MANUAL START: stand at the mapped start and FACE " +
                        "the first real corridor. Tap FACE PATH & START. " +
                        "No 2 m walk required; heading is your estimate."
            }
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBackground(0xB8000000.toInt(), dp(18).toFloat())
        }
        navigationStatusText = statusText
        overlay.addView(
            statusText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(dp(24), 0, dp(24), dp(116))
            },
        )

        val scanCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = roundedBackground(0xDC101820.toInt(), dp(14).toFloat())
            visibility = if (navigationOfflineEnabled) View.VISIBLE else View.GONE
        }
        navigationScanProgressCard = scanCard
        if (selectedScene != null || findMe != null) {
            val target = selectedScene
            val photo = android.widget.ImageView(activity).apply {
                visibility = if (target == null) View.GONE else View.VISIBLE
                setImageBitmap(target?.preview())
                contentDescription = target?.let { "Saved view of " + it.label }
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
            scenePhotoView = photo
            scanCard.addView(photo, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(120)))
        }
        findMe?.takeIf { it.guide >= 0 }?.let { search ->
            guideCaption = TextView(activity).apply {
                textSize = 12f
                setTextColor(0xFFB8D6FF.toInt())
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
                setOnClickListener {
                    showEntrancePhoto(search, (search.displayed + 1) % search.places.size)
                }
            }
            scanCard.addView(guideCaption)
            scenePhotoView?.setOnClickListener { guideCaption?.performClick() }
            showEntrancePhoto(search, search.guide)
        }
        if (regularEntranceSearch || (selectedScene != null && navigationStartMarkerBitmap != null)) {
            addSceneQrToggle(overlay, Gravity.TOP or Gravity.START, 112)
        }
        val scanLabel = TextView(activity).apply {
            text = if (findMe != null) "Looking for a saved place…"
                else selectedScene?.label ?: "FINDING START • 0% best scan evidence"
            if (selectedScene != null) {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            textSize = 13f
            setTextColor(Color.WHITE)
        }
        navigationScanProgressLabel = scanLabel
        scanCard.addView(scanLabel)
        val progress = ProgressBar(
            activity, null, android.R.attr.progressBarStyleHorizontal,
        ).apply {
            max = 100
            this.progress = 0
            isIndeterminate = false
            progressTintList = ColorStateList.valueOf(0xFF5AB5FF.toInt())
            progressBackgroundTintList =
                ColorStateList.valueOf(0xFF394550.toInt())
        }
        navigationScanProgressBar = progress
        scanCard.addView(
            progress,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(9),
            ).apply { topMargin = dp(6) },
        )
        val diagText = TextView(activity).apply {
            if (navigationScanner != null) visibility = View.GONE
            text = "Frames 0/12 • Move 0.0/7.0 cm"
            textSize = 10f
            setTextColor(0xFFD0DAE5.toInt())
        }
        navigationScanDiagnosticsText = diagText
        scanCard.addView(
            diagText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(5) },
        )
        overlay.addView(
            scanCard,
            FrameLayout.LayoutParams(
                if (selectedScene != null || findMe != null) dp(148) else FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (selectedScene != null || findMe != null) {
                    gravity = Gravity.TOP or Gravity.START
                    setMargins(dp(16), dp(168), 0, 0)
                } else {
                    gravity = Gravity.BOTTOM
                    setMargins(dp(24), 0, dp(24), dp(220))
                }
            },
        )

        val copyDiagnostics = Button(activity).apply {
            text = "COPY DIAG"
            textSize = 11f
            setTextColor(Color.WHITE)
            background = roundedBackground(0xB8000000.toInt(), dp(14).toFloat())
            visibility = if (navigationOfflineEnabled) View.VISIBLE else View.GONE
            setOnClickListener { copyOfflineDiagnostics() }
        }
        navigationCopyDiagnosticsButton = copyDiagnostics
        overlay.addView(
            copyDiagnostics,
            FrameLayout.LayoutParams(dp(112), dp(42)).apply {
                gravity = Gravity.TOP or Gravity.END
                setMargins(0, dp(112), dp(24), 0)
            },
        )

        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val quickAlign = Button(activity).apply {
            text = "FACE PATH\n& START"
            textSize = 12f
            setTextColor(Color.BLACK)
            background = roundedBackground(
                0xFF3DDC97.toInt(),
                dp(22).toFloat(),
            )
            setOnClickListener {
                if (navigationVerifiedOfflineRequired) return@setOnClickListener
                // The explicit manual option replaces automatic image locking
                // for this session; visual checkpoints remain available when
                // the user does not choose manual heading.
                if (navigationOfflineEnabled) {
                    logOfflineDiagnostic(
                        "MANUAL_QUICK_ALIGNMENT",
                        "offline visual reference disabled by user",
                    )
                    navigationOfflineEnabled = false
                    resetOfflineVisualSamples()
                    navigationScanProgressCard?.visibility = View.GONE
                }
                if (navigationVisualAnchorEnabled) {
                    navigationVisualAnchorEnabled = false
                    resetVisualAnchorSamples()
                }
                // A manually chosen camera pose does NOT verify a legacy QR
                // location even if this route originally had a named anchor.
                navigationAnchorLocalized = false
                setNavigationHud(
                    "Hold still at the mapped START, facing the first " +
                        "REAL corridor. Locking approximate heading...",
                )
                navigationQuickAlignRequested = true
            }
        }
        if (navigationVerifiedOfflineRequired) quickAlign.visibility = View.GONE
        navigationQuickAlignButton = quickAlign

        val align = Button(activity).apply {
            text = when {
                navigationOfflineEnabled -> "WALK ALIGN"
                navigationVisualAnchorEnabled -> "WALK ALIGN"
                navigationVisualSetupWarning != null -> "WALK ALIGN"
                navigationAnchorLocalized -> "WALK ALIGN"
                else -> "WALK ALIGN"
            }
            textSize = 14f
            setTextColor(Color.BLACK)
            background = roundedBackground(
                0xFF72A7FF.toInt(),
                dp(22).toFloat(),
            )
            setOnClickListener {
                if (navigationVerifiedOfflineRequired) return@setOnClickListener
                if (navigationOfflineEnabled) {
                    logOfflineDiagnostic(
                        "MANUAL_FALLBACK_SELECTED",
                        "automatic visual start scan disabled for current session",
                    )
                    navigationOfflineEnabled = false
                    resetOfflineVisualSamples()
                    navigationScanProgressCard?.visibility = View.GONE
                }
                if (navigationVisualAnchorEnabled) {
                    navigationVisualAnchorEnabled = false
                    resetVisualAnchorSamples()
                }
                alignmentRequested = true
                if (navigationCalibrationStart == null) {
                    setNavigationHud(
                        if (navigationAnchorLocalized) {
                            "Fixing $navigationStartLabel at this physical QR position..."
                        } else {
                            "Fixing the manual start position here..."
                        },
                    )
                } else {
                    setNavigationHud("Validating calibration trajectory and locking route transform...")
                }
            }
        }
        if (navigationVerifiedOfflineRequired) align.visibility = View.GONE
        navigationAlignButton = align

        val reanchor = Button(activity).apply {
            text = "SCAN LOCATION"
            textSize = 13f
            setTextColor(Color.BLACK)
            visibility = android.view.View.GONE
            background = roundedBackground(
                0xFF3DDC97.toInt(),
                dp(22).toFloat(),
            )
            setOnClickListener {
                if (!navigationOfflineEnabled &&
                    !navigationVisualAnchorEnabled &&
                    !navigationAnchorLocalized) {
                    navigationManualResetRequested = true
                    setNavigationHud(
                        "Stop walking. Return to the known start " +
                            "and face the real hallway before realigning.",
                    )
                } else if (routeScenes.size > 1) {
                    // Let the visitor identify the checkpoint deliberately.
                    // Similar rooms must never silently move an active route.
                    val choices = routeScenes
                    val labels = choices.map {
                        it.label + " • Floor " + navigationPoints[it.index].floor
                    }.toTypedArray()
                    android.app.AlertDialog.Builder(activity)
                        .setTitle("Which checkpoint are you at?")
                        .setItems(labels) { _, which ->
                            if (routeScenes === choices && navigationMode) {
                                requestedScene = choices[which]
                                navigationOfflineRescanRequested = true
                                navigationReanchorButton?.visibility = View.GONE
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else if (navigationOfflineEnabled) {
                    navigationOfflineRescanRequested = true
                    visibility = android.view.View.GONE
                    setNavigationHud(
                        "RE-LOCALIZING — look at the same entrance surface " +
                            "used during mapping. No physical QR required.",
                    )
                } else {
                    setNavigationHud("Opening location QR scanner...")
                    emitStatus("REANCHOR_REQUEST")
                }
            }
        }
        navigationReanchorButton = reanchor

        val exit = Button(activity).apply {
            text = "EXIT"
            textSize = 14f
            setTextColor(Color.WHITE)
            background = roundedBackground(
                0xB8000000.toInt(),
                dp(22).toFloat(),
            )
            setOnClickListener {
                emitStatus("NAV_CLOSED")
                mainHandler.post {
                    onNavigationClosed?.invoke() ?: stop()
                }
            }
        }
        navigationExitButton = exit

        controls.addView(
            quickAlign,
            LinearLayout.LayoutParams(0, dp(60), 3f).apply {
                marginEnd = dp(6)
            },
        )
        controls.addView(
            align,
            LinearLayout.LayoutParams(0, dp(60), 2f).apply {
                marginEnd = dp(6)
            },
        )
        controls.addView(
            reanchor,
            LinearLayout.LayoutParams(0, dp(56), 2f).apply {
                marginEnd = dp(8)
            },
        )
        controls.addView(
            exit,
            LinearLayout.LayoutParams(0, dp(60), 1f),
        )

        overlay.addView(
            controls,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(60),
            ).apply {
                gravity = Gravity.BOTTOM
                setMargins(dp(24), 0, dp(24), dp(42))
            },
        )

        activity.addContentView(
            overlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        navigationOverlay = overlay
    }

    private fun setNavigationAlignedUi() {
        mainHandler.post {
            navigationQuickAlignButton?.visibility = View.GONE
            navigationAlignButton?.apply {
                visibility = android.view.View.GONE
                isEnabled = true
                alpha = 1f
            }
            navigationReanchorButton?.apply {
                text = when {
                    routeScenes.size > 1 -> "SCAN CHECKPOINT"
                    navigationOfflineEnabled -> "RE-LOCK START"
                    !navigationVisualAnchorEnabled && !navigationAnchorLocalized ->
                        "RE-ALIGN"
                    else -> "SCAN LOCATION"
                }
                // Offline routes can re-localize without the physical scanner.
                visibility = android.view.View.VISIBLE
            }
        }
    }

    private fun setNavigationArrivalUi() {
        mainHandler.post {
            navigationArrowText?.apply {
                alpha = 1f
                rotation = 0f
                text = "✓"
                textSize = 52f
                setTextColor(0xFF3DDC97.toInt())
            }
            navigationStatusText?.text =
                "DESTINATION REACHED\n$navigationDestination"
            navigationAlignButton?.visibility = android.view.View.GONE
            navigationQuickAlignButton?.visibility = android.view.View.GONE
            navigationReanchorButton?.visibility = android.view.View.GONE
            navigationExitButton?.text = "DONE"
        }
    }

    private fun setNavigationArrow(angleDegrees: Float) {
        mainHandler.post {
            navigationArrowText?.apply {
                text = "▲"
                textSize = 48f
                setTextColor(0xFF3DDC97.toInt())
                alpha = 1f
                rotation = angleDegrees
            }
        }
    }

    private fun setNavigationArrowVisible(visible: Boolean) {
        mainHandler.post {
            navigationArrowText?.alpha = if (visible) 1f else 0f
        }
    }

    private fun setNavigationHud(text: String) {
        mainHandler.post {
            navigationStatusText?.text = text
        }
    }

    private fun roundedBackground(color: Int, radius: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }
    }

    private fun dp(value: Int): Int {
        return (value * activity.resources.displayMetrics.density).toInt()
    }

    private fun trackingFailureMessage(reason: String?): String? {
        return when (reason) {
            "INSUFFICIENT_LIGHT" ->
                "Tracking paused: the scene is too dark. Point the camera at a brighter area."
            "EXCESSIVE_MOTION" ->
                "Tracking paused: move the phone more slowly."
            "INSUFFICIENT_FEATURES" ->
                "Tracking paused: aim at textured surfaces, edges, signs, or objects."
            "CAMERA_UNAVAILABLE" ->
                "Tracking paused: camera unavailable."
            "BAD_STATE" ->
                "Tracking paused: ARCore entered a bad tracking state."
            else -> null
        }
    }

    private fun emitTrackingState(
        state: String,
        reason: String? = null,
    ) {
        if (
            state == lastCameraTrackingState &&
            reason == lastCameraTrackingReason
        ) {
            return
        }

        lastCameraTrackingState = state
        lastCameraTrackingReason = reason

        val payload = mutableMapOf<String, Any>(
            "type" to "status",
            "tracking" to state,
        )

        if (reason != null && reason != "NONE") {
            payload["code"] = reason

            val message = trackingFailureMessage(reason)
            if (message != null) {
                payload["message"] = message
            }
        }

        emit(payload)
    }

    private fun emitStatus(state: String) {
        if (state == "NAV_CLOSED" && navigationOfflineEnabled) {
            val mode = if (!regularEntranceSearch && (findMe != null || findStartedAt != 0L))
                "Find Me" else "AR Guide"
            val summary = buildString {
                appendLine("AR Campus V26 • $mode → $navigationDestination")
                appendLine("Verified starts: $navigationOfflineTotalAcceptedLocks, arrived: $navigationArrivalShown")
                synchronized(navigationOfflineDiagnosticLines) {
                    for (line in navigationOfflineDiagnosticLines) appendLine(line)
                }
            }
            val data = mutableMapOf("type" to "status", "tracking" to state, "message" to summary)
            installedStartId?.let { data["start_id"] = it }
            emit(data)
            return
        }
        emit(
            mapOf(
                "type" to "status",
                "tracking" to state,
            ),
        )
    }

    private fun emitError(code: String, message: String?) {
        emit(
            mapOf(
                "type" to "error",
                "tracking" to "ERROR",
                "code" to code,
                "message" to (message ?: "Unknown ARCore error"),
            ),
        )
    }

    private fun emit(payload: Map<String, Any>) {
        mainHandler.post {
            poseSinkProvider()?.success(payload)
        }
    }

    private fun cleanupFailedStart() {
        val oldOverlay = navigationOverlay
        val oldMappingVisualOverlay = mappingVisualOverlay
        val oldContinuous3DPreviewOverlay = continuous3DPreviewOverlay
        continuous3DPreviewEnabled = false
        continuous3DPreviewPoints = emptyList()
        continuous3DPreviewOverlay = null
        continuous3DPreviewStatus = null
        val oldView = surfaceView
        navigationOverlay = null
        mappingVisualOverlay = null
        mappingVisualStatusText = null
        navigationStatusText = null
        navigationScanProgressBar = null
        navigationScanProgressLabel = null
        navigationScanDiagnosticsText = null
        navigationScanProgressCard = null
        navigationCopyDiagnosticsButton = null
        navigationArrowText = null
        navigationAlignButton = null
        navigationQuickAlignButton = null
        navigationReanchorButton = null
        navigationExitButton = null
        surfaceView = null

        if (oldOverlay != null || oldView != null) {
            mainHandler.post {
                (oldOverlay?.parent as? ViewGroup)?.removeView(oldOverlay)
                (oldMappingVisualOverlay?.parent as? ViewGroup)
                    ?.removeView(oldMappingVisualOverlay)
                (oldContinuous3DPreviewOverlay?.parent as? ViewGroup)
                    ?.removeView(oldContinuous3DPreviewOverlay)
                if (oldOverlay == null && oldMappingVisualOverlay == null) {
                    (oldView?.parent as? ViewGroup)?.removeView(oldView)
                }
            }
        }

        try {
            session?.close()
        } catch (_: Exception) {
        }

        session = null
        started = false
        sessionResumed = false
        clearTrackingOrigin()
        clearNavigationFrame()
        navigationHeightAware = false
        latestCameraPose = null
        cameraTextureId = 0
        lastEmitNanos = 0L
        lastHudNanos = 0L
        navigationMode = false
        navigationAligned = false
        alignmentRequested = false
        navigationQuickAlignRequested = false
        navigationManualResetRequested = false
        resetNavigationCalibration()
        resetNavigationContinuity()
        navigationArrivalShown = false
        navigationPoints = emptyList()
        clearOfflineVisualStartConfiguration()
        clearMappingVisualAnchorConfiguration()
    }
}
