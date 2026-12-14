package com.computationalcam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.ColorSpaceTransform
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Rational
import android.util.Size
import com.computationalcam.pipeline.NativeRuntimeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Inspects all Camera2 IDs exposed by CameraManager and performs safe, controlled probing
 * of potentially hidden Xiaomi auxiliary lens IDs ("2", "3", "4") without crashing.
 */
class Camera2DiagnosticsProbe(private val context: Context) {

    private val cameraManager: CameraManager
        get() = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    suspend fun inspectStandardCameras(): List<CameraLensInfo> = withContext(Dispatchers.IO) {
        val manager = cameraManager
        val ids = runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())
        ids.mapNotNull { id ->
            runCatching {
                val chars = manager.getCameraCharacteristics(id)
                extractLensInfo(id, chars, isAuxiliaryProbed = false)
            }.getOrNull()
        }
    }

    /**
     * Controlled probe of auxiliary camera IDs ("2", "3", "4") that Xiaomi MIUI/HyperOS
     * may omit from getCameraIdList(). Always handles CameraAccessException / SecurityException /
     * IllegalArgumentException safely without crashing the app.
     */
    @SuppressLint("MissingPermission")
    suspend fun probeAuxiliaryCameras(
        candidateIds: List<String> = listOf("2", "3", "4"),
        attemptDirectOpen: Boolean = false
    ): List<AuxiliaryProbeResult> = withContext(Dispatchers.IO) {
        val manager = cameraManager
        val standardIds = runCatching { manager.cameraIdList.toSet() }.getOrDefault(emptySet())

        candidateIds.map { id ->
            val listed = standardIds.contains(id)
            var charsReadable = false
            var lensInfo: CameraLensInfo? = null
            var note = ""

            try {
                val chars = manager.getCameraCharacteristics(id)
                charsReadable = true
                lensInfo = extractLensInfo(id, chars, isAuxiliaryProbed = !listed)
                note = if (listed) {
                    "Exposta normalmente em getCameraIdList()."
                } else {
                    "Lente oculta detectada! getCameraCharacteristics(\"$id\") acessível no firmware."
                }
            } catch (e: IllegalArgumentException) {
                note = "ID \"$id\" inexistente ou bloqueado pela HAL (${e.message ?: "IllegalArgumentException"})."
            } catch (e: CameraAccessException) {
                note = "Acesso negado pela Camera2 HAL (reason=${e.reason}): ${e.message ?: "CameraAccessException"}"
            } catch (e: SecurityException) {
                note = "Permissão negada ao consultar ID \"$id\"."
            } catch (e: Throwable) {
                note = "Falha controlada ao inspecionar ID \"$id\": ${e.javaClass.simpleName}"
            }

            val openStatus = if (attemptDirectOpen && charsReadable) {
                trySafeDirectOpen(manager, id)
            } else if (!charsReadable) {
                "Não tentado (characteristics indisponível)"
            } else {
                "Characteristics OK (abertura direta não executada)"
            }

            AuxiliaryProbeResult(
                cameraId = id,
                listedInStandardIds = listed,
                characteristicsReadable = charsReadable,
                directOpenStatus = openStatus,
                lensInfo = lensInfo,
                diagnosticNote = note
            )
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun trySafeDirectOpen(manager: CameraManager, cameraId: String): String {
        val thread = HandlerThread("FireRAW-AuxProbe-$cameraId").apply { start() }
        val handler = Handler(thread.looper)
        return try {
            val result = withTimeoutOrNull(2500L) {
                suspendCancellableCoroutine<String> { cont ->
                    try {
                        manager.openCamera(
                            cameraId,
                            object : CameraDevice.StateCallback() {
                                override fun onOpened(camera: CameraDevice) {
                                    runCatching { camera.close() }
                                    if (cont.isActive) {
                                        cont.resume("SUCESSO: openCamera(\"$cameraId\") abriu e fechou com segurança")
                                    }
                                }

                                override fun onDisconnected(camera: CameraDevice) {
                                    runCatching { camera.close() }
                                    if (cont.isActive) {
                                        cont.resume("DESCONECTADA durante sonda")
                                    }
                                }

                                override fun onError(camera: CameraDevice, error: Int) {
                                    runCatching { camera.close() }
                                    if (cont.isActive) {
                                        cont.resume("BLOQUEADA pela HAL (onError=$error)")
                                    }
                                }
                            },
                            handler
                        )
                    } catch (e: SecurityException) {
                        if (cont.isActive) cont.resume("SEM PERMISSÃO CAMERA")
                    } catch (e: CameraAccessException) {
                        if (cont.isActive) cont.resume("CameraAccessException (reason=${e.reason})")
                    } catch (e: IllegalArgumentException) {
                        if (cont.isActive) cont.resume("ID rejeitado pelo openCamera")
                    } catch (e: Throwable) {
                        if (cont.isActive) cont.resume("Erro controlado: ${e.javaClass.simpleName}")
                    }
                }
            }
            result ?: "TIMEOUT (2.5s) ao abrir ID \"$cameraId\""
        } finally {
            thread.quitSafely()
        }
    }

    fun extractLensInfo(
        cameraId: String,
        chars: CameraCharacteristics,
        isAuxiliaryProbed: Boolean
    ): CameraLensInfo {
        val facingInt = chars.get(CameraCharacteristics.LENS_FACING)
        val facing = when (facingInt) {
            CameraCharacteristics.LENS_FACING_BACK -> LensFacing.BACK
            CameraCharacteristics.LENS_FACING_FRONT -> LensFacing.FRONT
            CameraCharacteristics.LENS_FACING_EXTERNAL -> LensFacing.EXTERNAL
            else -> LensFacing.UNKNOWN
        }

        val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1
        val hwLevelName = hardwareLevelToName(hwLevel)

        val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.toSet() ?: emptySet()
        val supportsRaw = capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val supportsManual = capabilities.contains(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
        )

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.toSet() ?: emptySet()
        val supportsOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

        val configMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = configMap?.getOutputSizes(ImageFormat.RAW_SENSOR)
            ?.sortedByDescending { it.width.toLong() * it.height.toLong() } ?: emptyList()
        val yuvSizes = configMap?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.sortedByDescending { it.width.toLong() * it.height.toLong() } ?: emptyList()
        val jpegSizes = configMap?.getOutputSizes(ImageFormat.JPEG)
            ?.sortedByDescending { it.width.toLong() * it.height.toLong() } ?: emptyList()

        val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.toList() ?: emptyList()
        val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
            ?.toList() ?: emptyList()

        val blackPatternObj = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val blackLevels = if (blackPatternObj != null) {
            val arr = IntArray(4)
            blackPatternObj.copyTo(arr, 0)
            arr.toList()
        } else {
            emptyList()
        }

        val cfaInt = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        val cfaName = when (cfaInt) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB -> "RGB"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO -> "MONO"
            else -> "N/D ($cfaInt)"
        }

        val illuminant1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 0
        val illuminant2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 0
        val forwardMatrix1 = colorSpaceTransformToRowMajorFloats(
            chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
        )
        val forwardMatrix2 = colorSpaceTransformToRowMajorFloats(
            chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
        )
        val colorTransform1 = colorSpaceTransformToRowMajorFloats(
            chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
        )
        val colorTransform2 = colorSpaceTransformToRowMajorFloats(
            chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
        )
        val calibrationTransform1 = colorSpaceTransformToRowMajorFloats(
            chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)
        )
        val calibrationTransform2 = colorSpaceTransformToRowMajorFloats(
            chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)
        )

        val displayLabel = inferLensDisplayLabel(cameraId, facing, focalLengths, rawSizes, yuvSizes)

        return CameraLensInfo(
            cameraId = cameraId,
            facing = facing,
            displayLabel = displayLabel,
            hardwareLevelCode = hwLevel,
            hardwareLevelName = hwLevelName,
            supportsRaw = supportsRaw,
            supportsManualSensor = supportsManual,
            supportsOis = supportsOis,
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            activeArrayWidth = activeRect?.width() ?: 0,
            activeArrayHeight = activeRect?.height() ?: 0,
            physicalWidthMm = physSize?.width ?: 0f,
            physicalHeightMm = physSize?.height ?: 0f,
            focalLengthsMm = focalLengths,
            apertures = apertures,
            rawSizes = rawSizes,
            yuvSizes = yuvSizes,
            jpegSizes = jpegSizes,
            isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
            exposureRangeNs = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
            evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE),
            evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP),
            blackLevelPattern = blackLevels,
            whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL),
            cfaArrangement = cfaInt,
            cfaLayoutName = cfaName,
            hasColorTransform1 = colorTransform1.size == 9,
            hasForwardMatrix1 = forwardMatrix1.size == 9,
            illuminant1 = illuminant1,
            illuminant2 = illuminant2,
            forwardMatrix1 = forwardMatrix1,
            forwardMatrix2 = forwardMatrix2,
            colorTransform1 = colorTransform1,
            colorTransform2 = colorTransform2,
            calibrationTransform1 = calibrationTransform1,
            calibrationTransform2 = calibrationTransform2,
            isAuxiliaryProbed = isAuxiliaryProbed
        )
    }

    private fun colorSpaceTransformToRowMajorFloats(transform: ColorSpaceTransform?): List<Float> {
        if (transform == null) return emptyList()
        return runCatching {
            val rationals = Array(9) { Rational(0, 1) }
            transform.copyElements(rationals, 0)
            rationals.map { r ->
                val f = r.toFloat()
                if (f.isFinite()) f else 0f
            }
        }.getOrDefault(emptyList())
    }

    private fun inferLensDisplayLabel(
        cameraId: String,
        facing: LensFacing,
        focalLengths: List<Float>,
        rawSizes: List<Size>,
        yuvSizes: List<Size>
    ): String {
        if (facing == LensFacing.FRONT) return "Frontal ($cameraId)"
        val focal = focalLengths.firstOrNull() ?: 0f
        val maxMp = ((rawSizes.firstOrNull() ?: yuvSizes.firstOrNull())
            ?.let { (it.width.toLong() * it.height.toLong()) / 1_000_000.0 } ?: 0.0)
        return when {
            cameraId == "0" -> "Principal ($cameraId)"
            focal in 0.1f..2.5f && maxMp >= 5.0 -> "Ultrawide ($cameraId)"
            maxMp in 0.5..3.5 -> "Macro ($cameraId)"
            else -> "Lente $cameraId"
        }
    }

    companion object {
        fun hardwareLevelToName(level: Int): String = when (level) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN ($level)"
        }

        fun buildDiagnosticsJson(
            lenses: List<CameraLensInfo>,
            auxProbes: List<AuxiliaryProbeResult>,
            nativeInfo: NativeRuntimeInfo
        ): String {
            val root = JSONObject()
            root.put("deviceManufacturer", Build.MANUFACTURER)
            root.put("deviceModel", Build.MODEL)
            root.put("deviceProduct", Build.PRODUCT)
            root.put("deviceCodename", Build.DEVICE)
            root.put("androidSdkInt", Build.VERSION.SDK_INT)

            val nativeObj = JSONObject().apply {
                put("loaded", nativeInfo.loaded)
                put("engine", nativeInfo.engine)
                put("phase", nativeInfo.phase)
                put("abi", nativeInfo.abi)
                put("cppStandard", nativeInfo.cppStandard)
                put("armNeonEnabled", nativeInfo.armNeonEnabled)
                put("cpuCores", nativeInfo.cpuCores)
                put("recommendedWorkers", nativeInfo.recommendedWorkers)
                put("nativeRamBudgetMb", nativeInfo.nativeRamBudgetMb)
            }
            root.put("nativeRuntime", nativeObj)

            val camerasArr = JSONArray()
            lenses.forEach { lens ->
                camerasArr.put(lensToJson(lens))
            }
            root.put("standardCameras", camerasArr)

            val auxArr = JSONArray()
            auxProbes.forEach { probe ->
                val obj = JSONObject().apply {
                    put("cameraId", probe.cameraId)
                    put("listedInStandardIds", probe.listedInStandardIds)
                    put("characteristicsReadable", probe.characteristicsReadable)
                    put("directOpenStatus", probe.directOpenStatus)
                    put("diagnosticNote", probe.diagnosticNote)
                    if (probe.lensInfo != null) {
                        put("lensInfo", lensToJson(probe.lensInfo))
                    }
                }
                auxArr.put(obj)
            }
            root.put("auxiliaryProbes", auxArr)

            return root.toString(2)
        }

        private fun lensToJson(lens: CameraLensInfo): JSONObject = JSONObject().apply {
            put("cameraId", lens.cameraId)
            put("displayLabel", lens.displayLabel)
            put("facing", lens.facing.name)
            put("hardwareLevel", lens.hardwareLevelName)
            put("supportsRaw", lens.supportsRaw)
            put("supportsManualSensor", lens.supportsManualSensor)
            put("supportsOis", lens.supportsOis)
            put("activeArray", "${lens.activeArrayWidth}x${lens.activeArrayHeight}")
            put("maxRawSize", lens.maxRawSize?.let { "${it.width}x${it.height}" } ?: "none")
            put("maxYuvSize", lens.maxYuvSize?.let { "${it.width}x${it.height}" } ?: "none")
            put("maxJpegSize", lens.maxJpegSize?.let { "${it.width}x${it.height}" } ?: "none")
            put("isoRange", lens.isoRange?.let { "${it.lower}-${it.upper}" } ?: "N/D")
            put("exposureRangeNs", lens.exposureRangeNs?.let { "${it.lower}-${it.upper}" } ?: "N/D")
            put("cfaLayout", lens.cfaLayoutName)
            put("whiteLevel", lens.whiteLevel ?: -1)
            put("blackLevelPattern", JSONArray(lens.blackLevelPattern))
            put("hasColorTransform1", lens.hasColorTransform1)
            put("hasForwardMatrix1", lens.hasForwardMatrix1)
        }
    }
}
