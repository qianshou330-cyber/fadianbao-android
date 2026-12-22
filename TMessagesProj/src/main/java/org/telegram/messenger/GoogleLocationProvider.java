package org.telegram.messenger;

import android.annotation.SuppressLint;
import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.core.util.Consumer;

import java.util.HashMap;

/**
 * Pure-Android LocationManager implementation of ILocationServiceProvider
 * (Google Play Services Location SDK removed in standalone build).
 */
@SuppressLint("MissingPermission")
public class GoogleLocationProvider implements ILocationServiceProvider {
    private LocationManager locationManager;
    private final HashMap<ILocationListener, LocationListener> listeners = new HashMap<>();

    @Override
    public void init(Context context) {
        if (context != null) {
            locationManager = (LocationManager) context.getApplicationContext().getSystemService(Context.LOCATION_SERVICE);
        }
    }

    @Override
    public ILocationRequest onCreateLocationRequest() {
        return new NativeLocationRequest();
    }

    @Override
    public void getLastLocation(Consumer<Location> callback) {
        if (callback == null) {
            return;
        }
        Location best = null;
        if (locationManager != null) {
            try {
                for (String provider : locationManager.getProviders(true)) {
                    Location loc = locationManager.getLastKnownLocation(provider);
                    if (loc != null && (best == null || loc.getTime() > best.getTime())) {
                        best = loc;
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        callback.accept(best);
    }

    @Override
    public synchronized void requestLocationUpdates(ILocationRequest request, ILocationListener locationListener) {
        if (locationManager == null || locationListener == null) {
            return;
        }
        removeLocationUpdates(locationListener);
        long interval = request instanceof NativeLocationRequest ? ((NativeLocationRequest) request).interval : 5000L;
        LocationListener androidListener = new LocationListener() {
            @Override
            public void onLocationChanged(@NonNull Location location) {
                locationListener.onLocationChanged(location);
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }

            @Override
            public void onProviderEnabled(@NonNull String provider) {
            }

            @Override
            public void onProviderDisabled(@NonNull String provider) {
            }
        };
        listeners.put(locationListener, androidListener);
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, interval, 0f, androidListener, Looper.getMainLooper());
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, interval, 0f, androidListener, Looper.getMainLooper());
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    @Override
    public synchronized void removeLocationUpdates(ILocationListener locationListener) {
        LocationListener androidListener = listeners.remove(locationListener);
        if (androidListener != null && locationManager != null) {
            try {
                locationManager.removeUpdates(androidListener);
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    @Override
    public void checkLocationSettings(ILocationRequest request, Consumer<Integer> callback) {
        if (callback == null) {
            return;
        }
        boolean enabled = false;
        if (locationManager != null) {
            try {
                enabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
            } catch (Throwable ignore) {
            }
        }
        callback.accept(enabled ? STATUS_SUCCESS : STATUS_SETTINGS_CHANGE_UNAVAILABLE);
    }

    @Override
    public IMapApiClient onCreateLocationServicesAPI(Context context, IAPIConnectionCallbacks connectionCallbacks, IAPIOnConnectionFailedListener failedListener) {
        return new IMapApiClient() {
            @Override
            public void connect() {
                if (connectionCallbacks != null) {
                    connectionCallbacks.onConnected(null);
                }
            }

            @Override
            public void disconnect() {
            }
        };
    }

    @Override
    public boolean checkServices() {
        return false;
    }

    public final static class NativeLocationRequest implements ILocationRequest {
        private long interval = 5000L;

        @Override
        public void setPriority(int priority) {
        }

        @Override
        public void setInterval(long interval) {
            this.interval = Math.max(1000L, interval);
        }

        @Override
        public void setFastestInterval(long interval) {
            if (interval > 0 && interval < this.interval) {
                this.interval = interval;
            }
        }
    }
}
