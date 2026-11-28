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
import android.util.Range;
import android.util.SizeF;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

    /**
     * Cache extra standalone camera IDs only after a complete probe. If CAMERA permission has
     * not been granted yet, an empty result is not cached so the scan can succeed later.
     */
    private static String [] extra_camera_ids = null;

    /**
     * Returns official Camera2 IDs plus additional standalone back-camera IDs exposed by some
     * vendor implementations. Physical IDs that belong to a logical camera but are hidden from
     * getCameraIdList() are never added here: Android 10+ permits reading their characteristics,
     * but requires them to be used through their parent logical camera.
     */
    static synchronized String [] getAllCameraIds(CameraManager manager) throws CameraAccessException {
        String [] official = manager.getCameraIdList();
        // Android 10+ explicitly restricts physical IDs that are absent from getCameraIdList()
        // to use inside their parent logical camera. They can be inspected for lens metadata,
        // but must never be appended here or passed to openCamera() as standalone devices.
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q )
            return official;
        if( extra_camera_ids == null ) {
            List<String> official_list = Arrays.asList(official);
            Set<String> physical_only_ids = new HashSet<>();
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ) {
                for(String official_id : official) {
                    try {
                        CameraCharacteristics logical = manager.getCameraCharacteristics(official_id);
                        Set<String> physical_ids = logical.getPhysicalCameraIds();
                        if( physical_ids != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ) {
                            for(String physical_id : physical_ids) {
                                if( !official_list.contains(physical_id) )
                                    physical_only_ids.add(physical_id);
                            }
                        }
                    }
                    catch(SecurityException e) {
                        if( MyDebug.LOG )
                            Log.w(TAG, "cannot inspect physical cameras before CAMERA permission", e);
                    }
                    catch(Throwable e) {
                        if( MyDebug.LOG )
                            Log.w(TAG, "failed to inspect physical IDs for " + official_id, e);
                    }
                }
            }

            List<String> extras = new ArrayList<>();
            boolean probe_complete = true;
            for(int i=0;i<=12;i++) {
                String id = String.valueOf(i);
                if( official_list.contains(id) || physical_only_ids.contains(id) )
                    continue;
                try {
                    CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
                    Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
                    if( facing == null ) {
                        // Incomplete metadata may indicate permission has not been granted yet.
                        probe_complete = false;
                    }
                    else if( facing == CameraMetadata.LENS_FACING_BACK ) {
                        if( MyDebug.LOG )
                            Log.d(TAG, "found additional standalone back camera id: " + id);
                        extras.add(id);
                    }
                }
                catch(SecurityException e) {
                    probe_complete = false;
                    if( MyDebug.LOG )
                        Log.w(TAG, "camera ID probe requires CAMERA permission: " + id, e);
                }
                catch(CameraAccessException e) {
                    probe_complete = false;
                    if( MyDebug.LOG )
                        Log.w(TAG, "temporary camera ID probe failure: " + id, e);
                }
                catch(Throwable e) {
                    // IllegalArgumentException normally means the probed numeric ID doesn't exist.
                    if( MyDebug.LOG && !(e instanceof IllegalArgumentException) )
                        Log.w(TAG, "camera ID probe failed: " + id, e);
                }
            }
            if( probe_complete )
                extra_camera_ids = extras.toArray(new String[0]);
        }
        if( extra_camera_ids == null || extra_camera_ids.length == 0 )
            return official;

        String [] all = new String[official.length + extra_camera_ids.length];
        System.arraycopy(official, 0, all, 0, official.length);
        System.arraycopy(extra_camera_ids, 0, all, official.length, extra_camera_ids.length);
        return all;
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
            String cameraIdS = getAllCameraIds(manager)[cameraId];
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraIdS);
            switch( characteristics.get(CameraCharacteristics.LENS_FACING) ) {
                case CameraMetadata.LENS_FACING_FRONT:
                    return CameraController.Facing.FACING_FRONT;
                case CameraMetadata.LENS_FACING_BACK:
                    return CameraController.Facing.FACING_BACK;
                case CameraMetadata.LENS_FACING_EXTERNAL:
                    return CameraController.Facing.FACING_EXTERNAL;
            }
            Log.e(TAG, "unknown camera_facing: " + characteristics.get(CameraCharacteristics.LENS_FACING));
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
        return CameraController.Facing.FACING_UNKNOWN;
    }

    @Override
    public String getDescription(Context context, int cameraId) {
        CameraManager manager = (CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
        String description = null;
        try {
            String cameraIdS = getAllCameraIds(manager)[cameraId];
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraIdS);

            switch( characteristics.get(CameraCharacteristics.LENS_FACING) ) {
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

            if( hasUltraWideLens(manager, characteristics) ) {
                description += ", " + context.getResources().getString(R.string.ultrawide);
            }
        }
        catch(Throwable e) {
            // see note under isFrontFacing() why we catch anything, not just CameraAccessException
            if( MyDebug.LOG )
                Log.e(TAG, "exception trying to get camera characteristics");
            e.printStackTrace();
        }
        return description;
    }

    /** Returns true when this logical camera can provide an ultra-wide view. */
    private static boolean hasUltraWideLens(CameraManager manager, CameraCharacteristics characteristics) {
        if( isUltraWideCharacteristics(characteristics) )
            return true;

        // Physical IDs are metadata-only on Android 10+ if they are not in getCameraIdList().
        // Inspect them through their logical parent, but do not expose them as openable cameras.
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ) {
            try {
                Set<String> physical_ids = characteristics.getPhysicalCameraIds();
                if( physical_ids != null ) {
                    for(String physical_id : physical_ids) {
                        try {
                            CameraCharacteristics physical = manager.getCameraCharacteristics(physical_id);
                            if( isUltraWideCharacteristics(physical) ) {
                                if( MyDebug.LOG )
                                    Log.d(TAG, "logical camera has ultra-wide physical lens: " + physical_id);
                                return true;
                            }
                        }
                        catch(Throwable e) {
                            if( MyDebug.LOG )
                                Log.w(TAG, "could not read physical camera characteristics: " + physical_id, e);
                        }
                    }
                }
            }
            catch(Throwable e) {
                if( MyDebug.LOG )
                    Log.w(TAG, "could not read physical camera IDs", e);
            }
        }

        // Some vendors omit physical lens metadata but expose the wider lens through the
        // logical camera's zoom-ratio range.
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ) {
            Range<Float> zoom_range = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if( zoom_range != null && zoom_range.getLower() > 0.0f && zoom_range.getLower() <= 0.70f )
                return true;
        }
        return false;
    }

    private static boolean isUltraWideCharacteristics(CameraCharacteristics characteristics) {
        if( characteristics == null )
            return false;
        SizeF view_angle = computeViewAngles(characteristics);
        return view_angle != null && view_angle.getWidth() > 90.5f;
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
        // A logical camera can expose several focal lengths. The shortest one gives the widest FOV.
        float shortest_focal_length = focal_lengths[0];
        for(float focal_length : focal_lengths) {
            if( focal_length > 0.0f && focal_length < shortest_focal_length )
                shortest_focal_length = focal_length;
        }
        float view_angle_x = (float)Math.toDegrees(2.0 * Math.atan2(physical_size.getWidth() * frac_x, (2.0 * shortest_focal_length)));
        float view_angle_y = (float)Math.toDegrees(2.0 * Math.atan2(physical_size.getHeight() * frac_y, (2.0 * shortest_focal_length)));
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
            String cameraIdS = getAllCameraIds(manager)[cameraId];
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraIdS);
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
