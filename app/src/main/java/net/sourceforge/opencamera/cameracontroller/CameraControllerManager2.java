package net.sourceforge.opencamera.cameracontroller;

import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.R;

import android.annotation.TargetApi;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.os.Build;
import android.util.Log;
import android.util.SizeF;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/** Provides support using Android 5's Camera 2 API. */
@TargetApi(Build.VERSION_CODES.LOLLIPOP)
public class CameraControllerManager2 extends CameraControllerManager {
    private static final String TAG = "CControllerManager2";
    private static final Object CAMERA_ID_LOCK = new Object();
    private static final WeakHashMap<Context, List<CameraIdEntry>> CAMERA_ID_CACHE =
            new WeakHashMap<>();

    private final Context context;

    /** A physical lens is opened through its logical camera parent. */
    private static final class CameraIdEntry {
        final String openCameraId;
        final String physicalCameraId;
        final CameraCharacteristics characteristics;
        final CameraController.Facing facing;

        CameraIdEntry(String openCameraId, String physicalCameraId,
                      CameraCharacteristics characteristics,
                      CameraController.Facing facing) {
            this.openCameraId = openCameraId;
            this.physicalCameraId = physicalCameraId;
            this.characteristics = characteristics;
            this.facing = facing;
        }
    }

    public CameraControllerManager2(Context context) {
        this.context = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        getCameraEntries(this.context);
    }

    @Override
    public int getNumberOfCameras() {
        return getCameraEntries(context).size();
    }

    @Override
    public CameraController.Facing getFacing(int cameraId) {
        CameraIdEntry entry = getCameraEntry(context, cameraId);
        return entry != null ? entry.facing : CameraController.Facing.FACING_UNKNOWN;
    }

    @Override
    public String getDescription(Context context, int cameraId) {
        CameraIdEntry entry = getCameraEntry(this.context, cameraId);
        if (entry == null || entry.characteristics == null)
            return null;

        String description;
        switch (entry.facing) {
            case FACING_FRONT:
                description = context.getResources().getString(R.string.front_camera);
                break;
            case FACING_BACK:
                description = context.getResources().getString(R.string.back_camera);
                break;
            case FACING_EXTERNAL:
                description = context.getResources().getString(R.string.external_camera);
                break;
            default:
                return null;
        }

        float intrinsicZoomRatio = getIntrinsicZoomRatio(entry, getCameraEntries(this.context));
        SizeF viewAngle = computeViewAngles(entry.characteristics);
        if (entry.facing == CameraController.Facing.FACING_BACK &&
                isMacroLens(entry.characteristics)) {
            description += ", Macro";
        }
        else if (viewAngle.getWidth() > 90.5f ||
                (entry.facing == CameraController.Facing.FACING_BACK &&
                        intrinsicZoomRatio > 0.0f && intrinsicZoomRatio < 0.85f)) {
            description += ", " + context.getResources().getString(R.string.ultrawide);
        }
        else if (entry.facing == CameraController.Facing.FACING_BACK &&
                intrinsicZoomRatio >= 1.5f) {
            description += ", Telephoto";
        }
        return description;
    }

    /** Maps Open Camera's stable integer camera index to CameraManager.openCamera's ID. */
    static String getOpenCameraId(Context context, int cameraId) {
        CameraIdEntry entry = getCameraEntry(context, cameraId);
        if (entry == null)
            throw new IllegalArgumentException("Invalid Camera2 camera index: " + cameraId);
        return entry.openCameraId;
    }

    /** Returns a physical output ID for a supplemental lens, or null for a normal camera. */
    static String getPhysicalCameraId(Context context, int cameraId) {
        CameraIdEntry entry = getCameraEntry(context, cameraId);
        return entry != null ? entry.physicalCameraId : null;
    }

    private static CameraIdEntry getCameraEntry(Context context, int cameraId) {
        List<CameraIdEntry> entries = getCameraEntries(context);
        if (cameraId < 0 || cameraId >= entries.size())
            return null;
        return entries.get(cameraId);
    }

    @TargetApi(Build.VERSION_CODES.P)
    private static List<CameraIdEntry> getCameraEntries(Context context) {
        Context appContext = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        synchronized (CAMERA_ID_LOCK) {
            List<CameraIdEntry> cached = CAMERA_ID_CACHE.get(appContext);
            if (cached != null)
                return cached;

            ArrayList<CameraIdEntry> entries = new ArrayList<>();
            Set<String> publicIds = new HashSet<>();
            Set<String> physicalIds = new HashSet<>();
            CameraManager manager = (CameraManager)appContext.getSystemService(Context.CAMERA_SERVICE);
            if (manager == null) {
                List<CameraIdEntry> empty = Collections.unmodifiableList(entries);
                CAMERA_ID_CACHE.put(appContext, empty);
                return empty;
            }

            String[] publicCameraIds;
            try {
                publicCameraIds = manager.getCameraIdList();
            }
            catch (Throwable e) {
                if (MyDebug.LOG)
                    Log.e(TAG, "exception trying to get camera IDs", e);
                publicCameraIds = new String[0];
            }

            // Preserve public IDs and their order so existing integer camera preferences
            // continue to point at the same built-in camera.
            for (String cameraId : publicCameraIds) {
                CameraCharacteristics characteristics =
                        getCharacteristicsOrNull(manager, cameraId);
                entries.add(new CameraIdEntry(cameraId, null, characteristics,
                        getFacing(characteristics)));
                publicIds.add(cameraId);
            }

            // Logical multi-camera physical IDs are not standalone CameraDevices. Keep the
            // logical parent as the open ID and retain the physical ID for output routing.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                for (String logicalCameraId : publicCameraIds) {
                    CameraCharacteristics logicalCharacteristics =
                            getCharacteristicsOrNull(manager, logicalCameraId);
                    if (logicalCharacteristics == null)
                        continue;
                    int[] capabilities = logicalCharacteristics.get(
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                    if (!containsCapability(capabilities,
                            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA))
                        continue;

                    Set<String> availablePhysicalIds;
                    try {
                        availablePhysicalIds = logicalCharacteristics.getPhysicalCameraIds();
                    }
                    catch (Throwable e) {
                        if (MyDebug.LOG)
                            Log.w(TAG, "could not read physical camera IDs for " + logicalCameraId, e);
                        continue;
                    }
                    if (availablePhysicalIds == null || availablePhysicalIds.isEmpty())
                        continue;

                    CameraController.Facing logicalFacing = getFacing(logicalCharacteristics);
                    for (String physicalCameraId : availablePhysicalIds) {
                        if (publicIds.contains(physicalCameraId) ||
                                physicalIds.contains(physicalCameraId))
                            continue;

                        CameraCharacteristics physicalCharacteristics =
                                getPhysicalCharacteristicsOrNull(manager, physicalCameraId);
                        if (physicalCharacteristics == null)
                            continue;

                        CameraController.Facing physicalFacing = getFacing(physicalCharacteristics);
                        if (physicalFacing == CameraController.Facing.FACING_UNKNOWN)
                            physicalFacing = logicalFacing;
                        if (logicalFacing != CameraController.Facing.FACING_UNKNOWN &&
                                physicalFacing != logicalFacing)
                            continue;

                        CameraIdEntry candidate = new CameraIdEntry(
                                logicalCameraId, physicalCameraId,
                                physicalCharacteristics, physicalFacing);
                        if (!isDistinctLens(candidate, entries, true))
                            continue;

                        entries.add(candidate);
                        physicalIds.add(physicalCameraId);
                        if (MyDebug.LOG)
                            Log.d(TAG, "discovered physical lens " + physicalCameraId +
                                    " through logical camera " + logicalCameraId);
                    }
                }
            }

            // Match Photon Camera's conservative vendor-ID probing: 0..5 and Samsung's
            // additional IDs. Failed or non-JPEG-capable probes are ignored safely.
            for (String cameraId : getProbeCameraIds()) {
                if (publicIds.contains(cameraId) || physicalIds.contains(cameraId))
                    continue;
                CameraCharacteristics characteristics =
                        getCharacteristicsOrNull(manager, cameraId);
                if (!isUsableProbedCamera(characteristics))
                    continue;

                CameraIdEntry candidate = new CameraIdEntry(
                        cameraId, null, characteristics, getFacing(characteristics));
                if (!isDistinctLens(candidate, entries, false))
                    continue;

                entries.add(candidate);
                if (MyDebug.LOG)
                    Log.d(TAG, "discovered vendor camera ID " + cameraId);
            }

            List<CameraIdEntry> result = Collections.unmodifiableList(entries);
            CAMERA_ID_CACHE.put(appContext, result);
            if (MyDebug.LOG)
                Log.d(TAG, "Camera2 lens list: " + describeEntries(result));
            return result;
        }
    }

    private static String describeEntries(List<CameraIdEntry> entries) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0)
                builder.append(", ");
            CameraIdEntry entry = entries.get(i);
            builder.append(i).append("=open:").append(entry.openCameraId);
            if (entry.physicalCameraId != null)
                builder.append("/physical:").append(entry.physicalCameraId);
        }
        return builder.toString();
    }

    private static List<String> getProbeCameraIds() {
        String manufacturer = Build.MANUFACTURER == null ? "" :
                Build.MANUFACTURER.toLowerCase(java.util.Locale.US);
        String model = Build.MODEL == null ? "" : Build.MODEL;

        // Photon Camera avoids speculative camera-ID probing on these vendor families.
        // Their normal public and logical/physical camera discovery still runs above.
        if (manufacturer.contains("google") ||
                manufacturer.contains("huawei") ||
                manufacturer.contains("honor") ||
                (manufacturer.contains("vivo") &&
                        ("V1914A".equalsIgnoreCase(model) || "V2023EA".equalsIgnoreCase(model)))) {
            return Collections.emptyList();
        }

        ArrayList<String> ids = new ArrayList<>();
        for (int id = 0; id <= 5; id++)
            ids.add(Integer.toString(id));
        if (manufacturer.contains("samsung")) {
            ids.add("52");
            ids.add("54");
            ids.add("56");
            ids.add("58");
        }
        return ids;
    }

    /** Photon Camera's macro heuristic: close-focus capability is expressed in diopters. */
    private static boolean isMacroLens(CameraCharacteristics characteristics) {
        if (characteristics == null)
            return false;
        Float minimumFocusDistance = characteristics.get(
                CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        return minimumFocusDistance != null && minimumFocusDistance >= 30.0f;
    }

    private static boolean containsCapability(int[] capabilities, int wanted) {
        if (capabilities == null)
            return false;
        for (int capability : capabilities) {
            if (capability == wanted)
                return true;
        }
        return false;
    }

    private static boolean isUsableProbedCamera(CameraCharacteristics characteristics) {
        if (characteristics == null)
            return false;
        int[] capabilities = characteristics.get(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (!containsCapability(capabilities,
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE))
            return false;
        if (getFacing(characteristics) == CameraController.Facing.FACING_UNKNOWN)
            return false;
        android.hardware.camera2.params.StreamConfigurationMap map =
                characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        android.util.Size[] jpegSizes = map != null ? map.getOutputSizes(ImageFormat.JPEG) : null;
        return jpegSizes != null && jpegSizes.length > 0;
    }

    private static boolean isDistinctLens(CameraIdEntry candidate,
                                          List<CameraIdEntry> entries,
                                          boolean physicalCandidate) {
        CameraController.Facing facing = candidate.facing;
        float candidateFocal = get35mmEquivalentFocalLength(candidate.characteristics);
        if (candidateFocal <= 0.0f)
            return false;

        boolean candidateIsMacro = isMacroLens(candidate.characteristics);
        float mainFocal = getMainBackFocalLength(entries, facing);
        if (!candidateIsMacro && facing == CameraController.Facing.FACING_BACK && mainFocal > 0.0f) {
            float ratio = candidateFocal / mainFocal;
            if (Math.abs(ratio - 1.0f) < (physicalCandidate ? 0.07f : 0.05f))
                return false;
        }

        for (CameraIdEntry existing : entries) {
            if (existing.facing != facing ||
                    isMacroLens(existing.characteristics) != candidateIsMacro)
                continue;
            float existingFocal = get35mmEquivalentFocalLength(existing.characteristics);
            if (existingFocal > 0.0f &&
                    Math.abs(candidateFocal - existingFocal) /
                            Math.max(candidateFocal, existingFocal) < 0.035f)
                return false;
        }
        return true;
    }

    private static float getMainBackFocalLength(List<CameraIdEntry> entries,
                                                 CameraController.Facing facing) {
        if (facing != CameraController.Facing.FACING_BACK)
            return 0.0f;
        float nearestFocal = 0.0f;
        float nearestDifference = Float.MAX_VALUE;
        ArrayList<Float> values = new ArrayList<>();
        for (CameraIdEntry entry : entries) {
            if (entry.physicalCameraId != null ||
                    entry.facing != CameraController.Facing.FACING_BACK)
                continue;
            float focal = get35mmEquivalentFocalLength(entry.characteristics);
            if (focal <= 0.0f)
                continue;
            values.add(focal);
            if (focal >= 18.0f && focal <= 36.0f) {
                float difference = Math.abs(focal - 24.0f);
                if (difference < nearestDifference) {
                    nearestFocal = focal;
                    nearestDifference = difference;
                }
            }
        }
        if (nearestFocal > 0.0f)
            return nearestFocal;
        if (values.isEmpty())
            return 0.0f;
        Collections.sort(values);
        return values.get(values.size() / 2);
    }

    private static float getIntrinsicZoomRatio(CameraIdEntry entry,
                                                List<CameraIdEntry> entries) {
        float focal = get35mmEquivalentFocalLength(entry.characteristics);
        float main = getMainBackFocalLength(entries, entry.facing);
        return focal > 0.0f && main > 0.0f ? focal / main : 0.0f;
    }

    private static float get35mmEquivalentFocalLength(CameraCharacteristics characteristics) {
        if (characteristics == null)
            return 0.0f;
        float[] focalLengths = characteristics.get(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        android.util.SizeF physicalSize = characteristics.get(
                CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focalLengths == null || focalLengths.length == 0 ||
                physicalSize == null || physicalSize.getWidth() <= 0.0f ||
                physicalSize.getHeight() <= 0.0f)
            return 0.0f;
        double diagonal = Math.hypot(physicalSize.getWidth(), physicalSize.getHeight());
        if (diagonal <= 0.0)
            return 0.0f;
        return (float)(focalLengths[0] * 43.2666153 / diagonal);
    }

    private static CameraCharacteristics getCharacteristicsOrNull(CameraManager manager,
                                                                     String cameraId) {
        try {
            return manager.getCameraCharacteristics(cameraId);
        }
        catch (Throwable e) {
            if (MyDebug.LOG)
                Log.d(TAG, "camera characteristics unavailable for " + cameraId + ": " + e);
            return null;
        }
    }

    @TargetApi(Build.VERSION_CODES.P)
    private static CameraCharacteristics getPhysicalCharacteristicsOrNull(CameraManager manager,
                                                                            String physicalCameraId) {
        try {
            return manager.getCameraCharacteristics(physicalCameraId);
        }
        catch (Throwable e) {
            if (MyDebug.LOG)
                Log.d(TAG, "physical camera characteristics unavailable for " +
                        physicalCameraId + ": " + e);
            return null;
        }
    }

    private static CameraController.Facing getFacing(CameraCharacteristics characteristics) {
        if (characteristics == null)
            return CameraController.Facing.FACING_UNKNOWN;
        Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
        if (facing == null)
            return CameraController.Facing.FACING_UNKNOWN;
        switch (facing) {
            case CameraMetadata.LENS_FACING_FRONT:
                return CameraController.Facing.FACING_FRONT;
            case CameraMetadata.LENS_FACING_BACK:
                return CameraController.Facing.FACING_BACK;
            case CameraMetadata.LENS_FACING_EXTERNAL:
                return CameraController.Facing.FACING_EXTERNAL;
            default:
                return CameraController.Facing.FACING_UNKNOWN;
        }
    }

    /** Computes horizontal and vertical view angles from CameraCharacteristics. */
    static SizeF computeViewAngles(CameraCharacteristics characteristics) {
        Rect activeSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        android.util.SizeF physicalSize = characteristics.get(
                CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        android.util.Size pixelSize = characteristics.get(
                CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        float[] focalLengths = characteristics.get(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        if (activeSize == null || physicalSize == null || pixelSize == null ||
                pixelSize.getWidth() <= 0 || pixelSize.getHeight() <= 0 ||
                focalLengths == null || focalLengths.length == 0 || focalLengths[0] <= 0.0f) {
            if (MyDebug.LOG)
                Log.e(TAG, "can't get camera view angles; using fallback");
            return new SizeF(55.0f, 43.0f);
        }

        float fracX = ((float)activeSize.width()) / (float)pixelSize.getWidth();
        float fracY = ((float)activeSize.height()) / (float)pixelSize.getHeight();
        float viewAngleX = (float)Math.toDegrees(2.0 *
                Math.atan2(physicalSize.getWidth() * fracX, 2.0 * focalLengths[0]));
        float viewAngleY = (float)Math.toDegrees(2.0 *
                Math.atan2(physicalSize.getHeight() * fracY, 2.0 * focalLengths[0]));
        if (MyDebug.LOG) {
            Log.d(TAG, "view_angle_x: " + viewAngleX);
            Log.d(TAG, "view_angle_y: " + viewAngleY);
        }
        return new SizeF(viewAngleX, viewAngleY);
    }

    static boolean isHardwareLevelSupported(CameraCharacteristics characteristics,
                                             int requiredLevel) {
        if (characteristics == null)
            return false;
        Integer reportedLevel = characteristics.get(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        if (reportedLevel == null)
            return false;
        int deviceLevel = reportedLevel;
        if (deviceLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY)
            return requiredLevel == deviceLevel;
        if (deviceLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL)
            deviceLevel = CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED;
        if (requiredLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL)
            requiredLevel = CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED;
        return requiredLevel <= deviceLevel;
    }

    /** Returns whether the specified Camera2 index supports at least LIMITED hardware. */
    public boolean allowCamera2Support(int cameraId) {
        CameraIdEntry entry = getCameraEntry(context, cameraId);
        if (entry == null)
            return false;
        CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        CameraCharacteristics openCharacteristics = manager != null
                ? getCharacteristicsOrNull(manager, entry.openCameraId) : null;
        return isHardwareLevelSupported(openCharacteristics,
                CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED);
    }
}
