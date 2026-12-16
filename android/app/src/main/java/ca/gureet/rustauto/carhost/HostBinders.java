package ca.gureet.rustauto.carhost;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.location.Location;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.car.app.IAppHost;
import androidx.car.app.ICarHost;
import androidx.car.app.ISurfaceCallback;
import androidx.car.app.navigation.INavigationHost;
import androidx.car.app.serialization.Bundleable;

/**
 * Host-side binders handed to a car app. Written in Java on purpose: these
 * extend the AIDL stubs that ship (restricted) inside androidx.car.app, and
 * the set of methods changes between library versions. Java does not require
 * {@code @Override}, so a method missing from one version is just an unused
 * method instead of a compile error. Every call is forwarded to {@link Events}.
 *
 * <p>{@code getInterfaceVersion} is implemented explicitly because newer AIDL
 * stubs leave it abstract (androidx did the same in its own stubs).
 */
@SuppressLint("RestrictedApi")
final class HostBinders {
    private HostBinders() {}

    /** What the car app asked the host to do. Called on binder threads. */
    interface Events {
        void startCarApp(@Nullable Intent intent);

        @Nullable
        IBinder getHost(@Nullable String type);

        void finish();

        void invalidate();

        void showToast(@Nullable CharSequence text, int duration);

        void setSurfaceCallback(@Nullable ISurfaceCallback callback);

        void other(String call);

        void navigationStarted();

        void navigationEnded();

        void updateTrip(@Nullable Bundleable trip);
    }

    static final class CarHost extends ICarHost.Stub {
        private final Events events;

        CarHost(Events events) {
            this.events = events;
        }

        @Override
        public int getInterfaceVersion() {
            return VERSION;
        }

        public void startCarApp(Intent intent) {
            events.startCarApp(intent);
        }

        public IBinder getHost(String type) {
            return events.getHost(type);
        }

        public void finish() {
            events.finish();
        }
    }

    static final class AppHost extends IAppHost.Stub {
        private final Events events;

        AppHost(Events events) {
            this.events = events;
        }

        @Override
        public int getInterfaceVersion() {
            return VERSION;
        }

        public void invalidate() {
            events.invalidate();
        }

        public void showToast(CharSequence text, int duration) {
            events.showToast(text, duration);
        }

        public void setSurfaceCallback(ISurfaceCallback callback) {
            events.setSurfaceCallback(callback);
        }

        public void sendLocation(Location location) {
            // Sent often while navigating; not interesting for the probe.
        }

        public void showAlert(Bundleable alert) {
            events.other("showAlert");
        }

        public void dismissAlert(int alertId) {
            events.other("dismissAlert(" + alertId + ")");
        }

        public Bundleable openMicrophone(Bundleable request) {
            events.other("openMicrophone (not supported)");
            return null;
        }
    }

    static final class NavigationHost extends INavigationHost.Stub {
        private final Events events;

        NavigationHost(Events events) {
            this.events = events;
        }

        @Override
        public int getInterfaceVersion() {
            return VERSION;
        }

        public void navigationStarted() {
            events.navigationStarted();
        }

        public void navigationEnded() {
            events.navigationEnded();
        }

        public void updateTrip(Bundleable trip) {
            events.updateTrip(trip);
        }

        public void setVoiceAssistantCapabilities(Bundleable capabilities) {
            events.other("setVoiceAssistantCapabilities");
        }
    }
}
