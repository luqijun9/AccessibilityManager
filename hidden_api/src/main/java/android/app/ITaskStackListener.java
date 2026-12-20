package android.app;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;

/**
 * 系统隐藏接口 ITaskStackListener 的编译时 Stub。
 * 运行时由 Android 系统 framework bootclasspath 提供真实实现，本模块仅通过 compileOnly 参与编译。
 */
@SuppressWarnings({"unused", "RedundantThrows"})
public interface ITaskStackListener {

    abstract class Stub extends Binder implements ITaskStackListener {
        public static ITaskStackListener asInterface(IBinder obj) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            throw new RuntimeException("Stub!");
        }
    }

    void onTaskStackChanged() throws Exception;

    void onTaskMovedToFront(int taskId) throws Exception;

    void onTaskMovedToFront(ActivityManager.RunningTaskInfo taskInfo) throws Exception;
}
