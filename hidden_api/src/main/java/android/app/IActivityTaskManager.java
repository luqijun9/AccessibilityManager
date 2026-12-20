package android.app;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;

import java.util.List;

/**
 * 系统隐藏接口 IActivityTaskManager 的编译时 Stub。
 * 运行时由 Android 系统 framework bootclasspath 提供真实实现，本模块仅通过 compileOnly 参与编译。
 */
@SuppressWarnings({"unused", "RedundantThrows"})
public interface IActivityTaskManager extends IInterface {

    abstract class Stub extends Binder implements IActivityTaskManager {
        public static IActivityTaskManager asInterface(IBinder obj) {
            throw new RuntimeException("Stub!");
        }
    }

    List<ActivityManager.RunningTaskInfo> getTasks(int maxNum) throws Exception;

    List<ActivityManager.RunningTaskInfo> getTasks(
            int maxNum, boolean filterOnlyVisibleRecents, boolean keepIntentExtra) throws Exception;

    List<ActivityManager.RunningTaskInfo> getTasks(
            int maxNum, boolean filterOnlyVisibleRecents, boolean keepIntentExtra, int displayId) throws Exception;

    void registerTaskStackListener(ITaskStackListener listener) throws Exception;

    void unregisterTaskStackListener(ITaskStackListener listener) throws Exception;
}
