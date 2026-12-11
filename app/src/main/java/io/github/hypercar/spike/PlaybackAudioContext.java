package io.github.hypercar.spike;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;

import androidx.annotation.RequiresApi;

/** AudioRecord is created in the shell UserService, not with the application's UID. */
public final class PlaybackAudioContext extends ContextWrapper {
    public PlaybackAudioContext(Context base) { super(base); }
    @Override public String getPackageName() { return "com.android.shell"; }
    @Override public String getOpPackageName() { return "com.android.shell"; }
    @Override public Context getApplicationContext() { return this; }
    // AttributionSource 是 API 31 才有的类型；API 30 框架不会调用这个覆盖方法。
    @RequiresApi(Build.VERSION_CODES.S)
    @Override public AttributionSource getAttributionSource() {
        return new AttributionSource.Builder(android.os.Process.myUid())
                .setPackageName("com.android.shell").build();
    }
    @Override public int getDeviceId() { return 0; }
}
