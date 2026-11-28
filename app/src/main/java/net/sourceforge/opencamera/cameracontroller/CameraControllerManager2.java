package net.sourceforge.opencamera.cameracontroller;

import net.sourceforge.opencamera.MyDebug;
import net.sourceforge.opencamera.R;

import android.annotation.TargetApi;
import android.content.Context;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.os.Build;
import android.util.Log;
import android.util.SizeF;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Provides support using Android 5's Camera 2 API
 *  android.hardware.camera2.*.
 */
@TargetApi(Build.VERSION_CODES.LOLLIPOP)
public class CameraControllerManager2 extends CameraControllerManager {
    private static final String TAG = "CControllerManager2";

    private final Context context;

    public CameraControllerManager2(Context context) {
        this.context = context;
    }

    /** One selectable camera entry. A physical child is opened through its logical parent. */
    private static final class CameraIdEntry {
        final String cameraId;
        final String physicalCameraId;
        boolean ultraWide;

        CameraIdEntry(String cameraId, String physicalCameraId, boolean ultraWide) {
            this.cameraId = cameraId;
            this.physicalCameraId = physicalCameraId;
            this.ultraWide = ultraWide;
        }
    }

    /** Camera IDs and physical lens entries are cached after the first safe discovery pass. */
    private static CameraIdEntry [] camera_id_entries;

    private static boolean isBackFacing(CameraCharacteristics characteristics) {
        Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
        return facing != null && facing == CameraMetadata.LENS_FACING_BACK;
    }

    /** VCamera-style classification: equivalent-35mm focal length, focal length and FOV. */
    private static boolean isUltraWide(CameraCharacteristics characteristics) {
        float [] focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF sensorSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focalLengths != null && focalLengths.length > 0) {
            float focalLength = focalLengths[0];
            if (focalLength > 0.0f) {
                if (focalLength <= 2.8f)
                    return true;
                if (sensorSize != null && sensorSize.getWidth() > 0.0f && sensorSize.getHeight() > 0.0f) {
                    double diagonal = Math.sqrt(sensorSize.getWidth() * sensorSize.getWidth()
                            + sensorSize.getHeight() * sensorSize.getHeight());
                    double equivalent35mm = focalLength * 43.27 / diagonal;
                    if (equivalent35mm >= 1.0 && equivalent35mm <= 20.0)
                        return true;
                    double horizontalFov = Math.toDegrees(2.0 * Math.atan2(sensorSize.getWidth(), 2.0 * focalLength));
                    if (horizontalFov >= 95.0)
                        return true;
                }
            }
        }
        return computeViewAngles(characteristics).getWidth() >= 95.0f;
    }

    /** Some logical cameras expose the ultra-wide module through zoom ratios below 1x only. */
    private static boolean hasLogicalUltraWide(CameraCharacteristics characteristics) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.util.Range<Float> range = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            return range != null && range.getLower() < 0.95f;
        }
        return false;
    }

    private static synchronized CameraIdEntry [] getAllCameraEntries(CameraManager manager) throws CameraAccessException {
        if (camera_id_entries != null)
            return camera_id_entries;

        String [] officialIds = manager.getCameraIdList();
        List<String> official = Arrays.asList(officialIds);
        List<CameraIdEntry> entries = new ArrayList<>();
        boolean hasStandaloneUltraWide = false;

        // Keep all official IDs in their original order so saved camera-index preferences remain valid.
        for (String id : officialIds) {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
            boolean ultraWide = isBackFacing(characteristics) && isUltraWide(characteristics);
            entries.add(new CameraIdEntry(id, null, ultraWide));
            if (ultraWide)
                hasStandaloneUltraWide = true;
        }

        // Some vendors expose auxiliary lenses through numeric IDs omitted from cameraIdList().
        // Probe defensively (same 0..12 range used by VCamera); ignore inaccessible or non-back IDs.
        for (int i = 0; i <= 12; i++) {
            String id = String.valueOf(i);
            if (official.contains(id))
                continue;
            try {
                CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
                if (isBackFacing(characteristics)) {
                    boolean ultraWide = isUltraWide(characteristics);
                    entries.add(new CameraIdEntry(id, null, ultraWide));
                    if (ultraWide)
                        hasStandaloneUltraWide = true;
                    if (MyDebug.LOG)
                        Log.d(TAG, "found extra hidden back camera id: " + id + (ultraWide ? " (ultra-wide)" : ""));
                }
            }
            catch (Throwable e) {
                // Vendor IDs are optional; a rejected probe must never stop camera discovery.
            }
        }

        // CameraCharacteristics for a physical child may also be readable through a numeric
        // vendor ID probe. Such an ID is not independently openable: keep it mapped to its logical
        // parent instead of accidentally treating it as a standalone camera.
        List<String> physicalChildIds = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            for (CameraIdEntry entry : entries) {
                if (entry.physicalCameraId != null)
                    continue;
                try {
                    CameraCharacteristics parent = manager.getCameraCharacteristics(entry.cameraId);
                    int [] capabilities = parent.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                    if (isBackFacing(parent) && capabilities != null && containsCapability(capabilities,
                            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
                        physicalChildIds.addAll(parent.getPhysicalCameraIds());
                    }
                }
                catch (Throwable e) {
                    // Ignore OEM metadata failures and continue scanning available camera IDs.
                }
            }
        }
        for (int i = entries.size() - 1; i >= 0; i--) {
            CameraIdEntry entry = entries.get(i);
            if (entry.physicalCameraId == null && !official.contains(entry.cameraId)
                    && physicalChildIds.contains(entry.cameraId)) {
                if (MyDebug.LOG)
                    Log.d(TAG, "mapped hidden physical ID to its logical parent: " + entry.cameraId);
                entries.remove(i);
            }
        }
        hasStandaloneUltraWide = false;
        for (CameraIdEntry entry : entries) {
            if (entry.ultraWide) {
                hasStandaloneUltraWide = true;
                break;
            }
        }

        // On logical multi-camera devices, register an ultra-wide physical child as a selectable
        // lens. The logical parent remains the openable CameraDevice; CameraController2 routes the
        // outputs through OutputConfiguration.setPhysicalCameraId().
        boolean foundPhysicalUltraWide = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !hasStandaloneUltraWide) {
            for (CameraIdEntry entry : entries) {
                if (entry.physicalCameraId != null)
                    continue;
                CameraCharacteristics parent;
                try {
                    parent = manager.getCameraCharacteristics(entry.cameraId);
                }
                catch (Throwable e) {
                    continue;
                }
                if (!isBackFacing(parent))
                    continue;
                int [] capabilities = parent.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                if (capabilities == null || !containsCapability(capabilities,
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA))
                    continue;

                for (String physicalId : parent.getPhysicalCameraIds()) {
                    try {
                        CameraCharacteristics physical = manager.getCameraCharacteristics(physicalId);
                        Integer physicalFacing = physical.get(CameraCharacteristics.LENS_FACING);
                        if ((physicalFacing == null || physicalFacing == CameraMetadata.LENS_FACING_BACK)
                                && isUltraWide(physical)) {
                            entries.add(new CameraIdEntry(entry.cameraId, physicalId, true));
                            foundPhysicalUltraWide = true;
                            if (MyDebug.LOG)
                                Log.d(TAG, "found logical physical ultra-wide camera: parent=" + entry.cameraId + ", physical=" + physicalId);
                            break;
                        }
                    }
                    catch (Throwable e) {
                        // A single inaccessible physical ID must not prevent discovery of the others.
                    }
                }
                if (foundPhysicalUltraWide)
                    break;
            }
        }

        // Fallback: logical zoom below 0.95x is evidence that the logical camera can reach its
        // optical ultra-wide module even when the OEM does not publish physical child IDs.
        if (!hasStandaloneUltraWide && !foundPhysicalUltraWide) {
            for (CameraIdEntry entry : entries) {
                if (entry.physicalCameraId != null)
                    continue;
                try {
                    CameraCharacteristics characteristics = manager.getCameraCharacteristics(entry.cameraId);
                    if (isBackFacing(characteristics) && hasLogicalUltraWide(characteristics)) {
                        entry.ultraWide = true;
                        if (MyDebug.LOG)
                            Log.d(TAG, "logical camera exposes an ultra-wide zoom range: " + entry.cameraId);
                        break;
                    }
                }
                catch (Throwable e) {
                    // Continue to the next candidate.
                }
            }
        }

        camera_id_entries = entries.toArray(new CameraIdEntry[0]);
        if (MyDebug.LOG)
            Log.d(TAG, "discovered camera entries: " + camera_id_entries.length);
        return camera_id_entries;
    }

    private static boolean containsCapability(int [] capabilities, int target) {
        for (int capability : capabilities) {
            if (capability == target)
                return true;
        }
        return false;
    }

    /** Returns the actual CameraDevice IDs. Physical-child entries intentionally repeat the parent ID. */
    static String [] getAllCameraIds(CameraManager manager) throws CameraAccessException {
        CameraIdEntry [] entries = getAllCameraEntries(manager);
        String [] ids = new String[entries.length];
        for (int i = 0; i < entries.length; i++)
            ids[i] = entries[i].cameraId;
        return ids;
    }

    /** Returns a physical child ID for a selectable physical lens, or null for a standalone camera. */
    static String getPhysicalCameraId(CameraManager manager, int cameraIndex) throws CameraAccessException {
        CameraIdEntry [] entries = getAllCameraEntries(manager);
        if (cameraIndex < 0 || cameraIndex >= entries.length)
            throw new IndexOutOfBoundsException("Invalid camera index: " + cameraIndex);
        return entries[cameraIndex].physicalCameraId;
    }

    @Override
    public int getNumberOfCameras() {
        CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        try {
            return getAllCameraIds(manager).length;
        }
        catch(Throwable e) {
            // in theory we should only get CameraAccessException, but Google Play shows we can get a variety of exceptions
            // from some devices, e.g., AssertionError, IllegalArgumentException, RuntimeException, so just catch everything!
            // We don't want users to experience a crash just because of buggy camera2 drivers - instead the user can switch
            // back to old camera API.
            if( MyDebug.LOG )
                Log.e(TAG, "exception trying to get camera ids");
            e.printStackTrace();
        }
        return 0;
    }

    @Override
    public CameraController.Facing getFacing(int cameraId) {
        CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        try {
            CameraIdEntry entry = getAllCameraEntries(manager)[cameraId];
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(
                    entry.physicalCameraId != null ? entry.physicalCameraId : entry.cameraId);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            // Some vendors omit LENS_FACING from the physical child metadata; inherit it from the parent.
            if (facing == null && entry.physicalCameraId != null) {
                characteristics = manager.getCameraCharacteristics(entry.cameraId);
                facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            }
            if (facing != null) {
                switch (facing) {
                    case CameraMetadata.LENS_FACING_FRONT:
                        return CameraController.Facing.FACING_FRONT;
                    case CameraMetadata.LENS_FACING_BACK:
                        return CameraController.Facing.FACING_BACK;
                    case CameraMetadata.LENS_FACING_EXTERNAL:
                        return CameraController.Facing.FACING_EXTERNAL;
                }
            }
            Log.e(TAG, "unknown camera_facing: " + facing);
        }
        catch(Throwable e) {
            if( MyDebug.LOG )
                Log.e(TAG, "exception trying to get camera characteristics");
            e.printStackTrace();
        }
        return CameraController.Facing.FACING_UNKNOWN;
    }

    @Override
    public String getDescription(Context context, int cameraId) {
        CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        String description = null;
        try {
            CameraIdEntry entry = getAllCameraEntries(manager)[cameraId];
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(
                    entry.physicalCameraId != null ? entry.physicalCameraId : entry.cameraId);
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            if (facing == null && entry.physicalCameraId != null) {
                characteristics = manager.getCameraCharacteristics(entry.cameraId);
                facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            }

            if (facing == null)
                return null;
            switch (facing) {
                case CameraMetadata.LENS_FACING_FRONT:
                    description = context.getResources().getString(R.string.front_camera);
                    break;
                case CameraMetadata.LENS_FACING_BACK:
                    description = context.getResources().getString(R.string.back_camera);
                    break;
                case CameraMetadata.LENS_FACING_EXTERNAL:
                    description = context.getResources().getString(R.string.external_camera);
                    break;
                default:
                    Log.e(TAG, "unknown camera type");
                    return null;
            }

            if (entry.ultraWide)
                description += ", " + context.getResources().getString(R.string.ultrawide);
        }
        catch(Throwable e) {
            if( MyDebug.LOG )
                Log.e(TAG, "exception trying to get camera characteristics");
            e.printStackTrace();
        }
        return description;
    }

    /** Helper class to compute view angles from the CameraCharacteristics.
     * @return The width and height of the returned size represent the x and y view angles in
     *         degrees.
     */
    static SizeF computeViewAngles(CameraCharacteristics characteristics) {
        // Note this is an approximation (see http://stackoverflow.com/questions/39965408/what-is-the-android-camera2-api-equivalent-of-camera-parameters-gethorizontalvie ).
        // This does not take into account the aspect ratio of the preview or camera, it's up to the caller to do this (e.g., see Preview.getViewAngleX(), getViewAngleY()).
        Rect active_size = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        SizeF physical_size = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        android.util.Size pixel_size = characteristics.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        float [] focal_lengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        if( active_size == null || physical_size == null || pixel_size == null || focal_lengths == null || focal_lengths.length == 0 ) {
            // in theory this should never happen according to the documentation, but I've had a report of physical_size (SENSOR_INFO_PHYSICAL_SIZE)
            // being null on an EXTERNAL Camera2 device, see https://sourceforge.net/p/opencamera/tickets/754/
            if( MyDebug.LOG ) {
                Log.e(TAG, "can't get camera view angles");
            }
            // fall back to a default
            return new SizeF(55.0f, 43.0f);
        }
        //camera_features.view_angle_x = (float)Math.toDegrees(2.0 * Math.atan2(physical_size.getWidth(), (2.0 * focal_lengths[0])));
        //camera_features.view_angle_y = (float)Math.toDegrees(2.0 * Math.atan2(physical_size.getHeight(), (2.0 * focal_lengths[0])));
        float frac_x = ((float)active_size.width())/(float)pixel_size.getWidth();
        float frac_y = ((float)active_size.height())/(float)pixel_size.getHeight();
        float view_angle_x = (float)Math.toDegrees(2.0 * Math.atan2(physical_size.getWidth() * frac_x, (2.0 * focal_lengths[0])));
        float view_angle_y = (float)Math.toDegrees(2.0 * Math.atan2(physical_size.getHeight() * frac_y, (2.0 * focal_lengths[0])));
        if( MyDebug.LOG ) {
            Log.d(TAG, "frac_x: " + frac_x);
            Log.d(TAG, "frac_y: " + frac_y);
            Log.d(TAG, "view_angle_x: " + view_angle_x);
            Log.d(TAG, "view_angle_y: " + view_angle_y);
        }
        return new SizeF(view_angle_x, view_angle_y);
    }

    /* Returns true if the device supports the required hardware level, or better.
     * See https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics#INFO_SUPPORTED_HARDWARE_LEVEL .
     * From Android N, higher levels than "FULL" are possible, that will have higher integer values.
     * Also see https://sourceforge.net/p/opencamera/tickets/141/ .
     */
    static boolean isHardwareLevelSupported(CameraCharacteristics c, int requiredLevel) {
        int deviceLevel = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        if( MyDebug.LOG ) {
            switch (deviceLevel) {
                case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY:
                    Log.d(TAG, "Camera has LEGACY Camera2 support");
                    break;
                case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL:
                    Log.d(TAG, "Camera has EXTERNAL Camera2 support");
                    break;
                case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED:
                    Log.d(TAG, "Camera has LIMITED Camera2 support");
                    break;
                case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL:
                    Log.d(TAG, "Camera has FULL Camera2 support");
                    break;
                case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3:
                    Log.d(TAG, "Camera has Level 3 Camera2 support");
                    break;
                default:
                    Log.d(TAG, "Camera has unknown Camera2 support: " + deviceLevel);
                    break;
            }
        }

        // need to treat legacy and external as special cases; otherwise can then use numerical comparison

        if( deviceLevel == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY ) {
            return requiredLevel == deviceLevel;
        }

        if( deviceLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL ) {
            deviceLevel = CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED;
        }
        if( requiredLevel == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL ) {
            requiredLevel = CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED;
        }

        return requiredLevel <= deviceLevel;
    }

    /* Rather than allowing Camera2 API on all Android 5+ devices, we restrict it to certain cases.
     * This returns whether the specified camera has at least LIMITED support.
     */
    public boolean allowCamera2Support(int cameraId) {
        CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        try {
            CameraIdEntry entry = getAllCameraEntries(manager)[cameraId];
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(entry.cameraId);
            //return isHardwareLevelSupported(characteristics, CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY);
            return isHardwareLevelSupported(characteristics, CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED);
        }
        catch(Throwable e) {
            // in theory we should only get CameraAccessException, but Google Play shows we can get a variety of exceptions
            // from some devices, e.g., AssertionError, IllegalArgumentException, RuntimeException, so just catch everything!
            // We don't want users to experience a crash just because of buggy camera2 drivers - instead the user can switch
            // back to old camera API.
            if( MyDebug.LOG )
                Log.e(TAG, "exception trying to get camera characteristics");
            e.printStackTrace();
        }
        return false;
    }
}
