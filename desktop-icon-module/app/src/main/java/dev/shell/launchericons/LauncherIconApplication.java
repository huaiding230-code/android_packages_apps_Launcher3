package dev.shell.launchericons;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/** Supplies the LSPosed Remote API connection to the module's editor activity. */
public final class LauncherIconApplication extends Application
        implements XposedServiceHelper.OnServiceListener {

    private static volatile XposedService sService;
    private static volatile ServiceReadyListener sServiceReadyListener;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    public interface ServiceReadyListener {
        void onServiceReady();
    }

    public static void setServiceReadyListener(ServiceReadyListener listener) {
        sServiceReadyListener = listener;
        XposedService service = sService;
        if (listener != null && service != null) {
            listener.onServiceReady();
        }
    }

    public static void clearServiceReadyListener(ServiceReadyListener listener) {
        if (sServiceReadyListener == listener) {
            sServiceReadyListener = null;
        }
    }

    private static void dispatchServiceReady(
            ServiceReadyListener listener, XposedService service) {
        if (listener == null || service == null) return;
        MAIN_HANDLER.post(() -> {
            if (sService == service && sServiceReadyListener == listener) {
                listener.onServiceReady();
            }
        });
    }

    public static XposedService getService() {
        return sService;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        XposedServiceHelper.registerListener(this);
    }

    @Override
    public void onServiceBind(XposedService service) {
        sService = service;
        dispatchServiceReady(sServiceReadyListener, service);
    }

    @Override
    public void onServiceDied(XposedService service) {
        if (sService == service) {
            sService = null;
        }
    }
}
