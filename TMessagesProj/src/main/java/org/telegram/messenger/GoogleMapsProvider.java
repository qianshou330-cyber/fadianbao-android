package org.telegram.messenger;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.location.Location;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

import androidx.core.util.Consumer;

import java.util.List;

/**
 * Pure-Android no-op IMapsProvider stub (Google Play Services Maps SDK removed in standalone build).
 */
public class GoogleMapsProvider implements IMapsProvider {

    @Override
    public void initializeMaps(Context context) {
    }

    @Override
    public IMapView onCreateMapView(Context context) {
        return new StubMapView(context);
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLng(LatLng latLng) {
        return new StubCameraUpdate(latLng, 15f);
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLngZoom(LatLng latLng, float zoom) {
        return new StubCameraUpdate(latLng, zoom);
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLngBounds(ILatLngBounds bounds, int padding) {
        LatLng center = bounds != null ? bounds.getCenter() : new LatLng(0, 0);
        return new StubCameraUpdate(center, 15f);
    }

    @Override
    public ILatLngBoundsBuilder onCreateLatLngBoundsBuilder() {
        return new StubLatLngBoundsBuilder();
    }

    @Override
    public IMapStyleOptions loadRawResourceStyle(Context context, int resId) {
        return new StubMapStyleOptions();
    }

    @Override
    public String getMapsAppPackageName() {
        return "";
    }

    @Override
    public int getInstallMapsString() {
        return R.string.OpenInExternalApp;
    }

    @Override
    public IMarkerOptions onCreateMarkerOptions() {
        return new StubMarkerOptions();
    }

    @Override
    public ICircleOptions onCreateCircleOptions() {
        return new StubCircleOptions();
    }

    public final static class StubMapImpl implements IMap {
        private CameraPosition cameraPosition = new CameraPosition(new LatLng(0, 0), 15f);

        @Override
        public void setMapType(int mapType) {
        }

        @Override
        public float getMaxZoomLevel() {
            return 21f;
        }

        @Override
        public float getMinZoomLevel() {
            return 2f;
        }

        @Override
        public void setMyLocationEnabled(boolean enabled) {
        }

        @Override
        public IUISettings getUiSettings() {
            return new StubUISettings();
        }

        @Override
        public void setOnCameraMoveStartedListener(OnCameraMoveStartedListener onCameraMoveStartedListener) {
        }

        @Override
        public void setOnCameraIdleListener(Runnable callback) {
        }

        @Override
        public CameraPosition getCameraPosition() {
            return cameraPosition;
        }

        @Override
        public void setOnMapLoadedCallback(Runnable callback) {
            if (callback != null) {
                callback.run();
            }
        }

        @Override
        public IProjection getProjection() {
            return latLng -> new Point(0, 0);
        }

        @Override
        public void setPadding(int left, int top, int right, int bottom) {
        }

        @Override
        public void setMapStyle(IMapStyleOptions style) {
        }

        @Override
        public IMarker addMarker(IMarkerOptions markerOptions) {
            LatLng pos = markerOptions instanceof StubMarkerOptions && ((StubMarkerOptions) markerOptions).pos != null
                ? ((StubMarkerOptions) markerOptions).pos
                : new LatLng(0, 0);
            return new StubMarker(pos);
        }

        @Override
        public ICircle addCircle(ICircleOptions circleOptions) {
            double radius = circleOptions instanceof StubCircleOptions ? ((StubCircleOptions) circleOptions).radius : 0;
            return new StubCircle(radius);
        }

        @Override
        public void setOnMyLocationChangeListener(Consumer<Location> callback) {
        }

        @Override
        public void setOnMarkerClickListener(OnMarkerClickListener markerClickListener) {
        }

        @Override
        public void setOnCameraMoveListener(Runnable callback) {
        }

        @Override
        public void animateCamera(ICameraUpdate update) {
            applyCameraUpdate(update);
        }

        @Override
        public void animateCamera(ICameraUpdate update, ICancelableCallback callback) {
            applyCameraUpdate(update);
            if (callback != null) {
                callback.onFinish();
            }
        }

        @Override
        public void animateCamera(ICameraUpdate update, int duration, ICancelableCallback callback) {
            applyCameraUpdate(update);
            if (callback != null) {
                callback.onFinish();
            }
        }

        @Override
        public void moveCamera(ICameraUpdate update) {
            applyCameraUpdate(update);
        }

        private void applyCameraUpdate(ICameraUpdate update) {
            if (update instanceof StubCameraUpdate) {
                StubCameraUpdate u = (StubCameraUpdate) update;
                if (u.target != null) {
                    cameraPosition = new CameraPosition(u.target, u.zoom);
                }
            }
        }
    }

    public final static class StubMarker implements IMarker {
        private Object tag;
        private LatLng position;

        private StubMarker(LatLng position) {
            this.position = position;
        }

        @Override
        public Object getTag() {
            return tag;
        }

        @Override
        public void setTag(Object tag) {
            this.tag = tag;
        }

        @Override
        public LatLng getPosition() {
            return position;
        }

        @Override
        public void setPosition(LatLng latLng) {
            this.position = latLng;
        }

        @Override
        public void setRotation(float rotation) {
        }

        @Override
        public void setIcon(Bitmap bitmap) {
        }

        @Override
        public void setIcon(int resId) {
        }

        @Override
        public void remove() {
        }
    }

    public final static class StubCircle implements ICircle {
        private double radius;

        private StubCircle(double radius) {
            this.radius = radius;
        }

        @Override
        public void setStrokeColor(int color) {
        }

        @Override
        public void setFillColor(int color) {
        }

        @Override
        public void setRadius(double radius) {
            this.radius = radius;
        }

        @Override
        public double getRadius() {
            return radius;
        }

        @Override
        public void setCenter(LatLng latLng) {
        }

        @Override
        public void remove() {
        }
    }

    public final static class StubUISettings implements IUISettings {
        @Override
        public void setMyLocationButtonEnabled(boolean enabled) {
        }

        @Override
        public void setZoomControlsEnabled(boolean enabled) {
        }

        @Override
        public void setCompassEnabled(boolean enabled) {
        }
    }

    public final static class StubCircleOptions implements ICircleOptions {
        private double radius;

        @Override
        public ICircleOptions center(LatLng latLng) {
            return this;
        }

        @Override
        public ICircleOptions radius(double radius) {
            this.radius = radius;
            return this;
        }

        @Override
        public ICircleOptions strokeColor(int color) {
            return this;
        }

        @Override
        public ICircleOptions fillColor(int color) {
            return this;
        }

        @Override
        public ICircleOptions strokePattern(List<PatternItem> patternItems) {
            return this;
        }

        @Override
        public ICircleOptions strokeWidth(int width) {
            return this;
        }
    }

    public final static class StubMarkerOptions implements IMarkerOptions {
        private LatLng pos = new LatLng(0, 0);

        @Override
        public IMarkerOptions position(LatLng latLng) {
            this.pos = latLng;
            return this;
        }

        @Override
        public IMarkerOptions icon(Bitmap bitmap) {
            return this;
        }

        @Override
        public IMarkerOptions icon(int resId) {
            return this;
        }

        @Override
        public IMarkerOptions anchor(float lat, float lng) {
            return this;
        }

        @Override
        public IMarkerOptions title(String title) {
            return this;
        }

        @Override
        public IMarkerOptions snippet(String snippet) {
            return this;
        }

        @Override
        public IMarkerOptions flat(boolean flat) {
            return this;
        }
    }

    public final static class StubLatLngBoundsBuilder implements ILatLngBoundsBuilder {
        private LatLng last = new LatLng(0, 0);

        @Override
        public ILatLngBoundsBuilder include(LatLng latLng) {
            if (latLng != null) {
                last = latLng;
            }
            return this;
        }

        @Override
        public ILatLngBounds build() {
            final LatLng center = last;
            return () -> center;
        }
    }

    public final static class StubMapView implements IMapView {
        private final FrameLayout view;
        private ITouchInterceptor dispatchInterceptor;
        private ITouchInterceptor interceptInterceptor;
        private Runnable onLayoutListener;

        private StubMapView(Context context) {
            view = new FrameLayout(context) {
                @Override
                public boolean dispatchTouchEvent(MotionEvent ev) {
                    if (dispatchInterceptor != null) {
                        return dispatchInterceptor.onInterceptTouchEvent(ev, super::dispatchTouchEvent);
                    }
                    return super.dispatchTouchEvent(ev);
                }

                @Override
                public boolean onInterceptTouchEvent(MotionEvent ev) {
                    if (interceptInterceptor != null) {
                        return interceptInterceptor.onInterceptTouchEvent(ev, super::onInterceptTouchEvent);
                    }
                    return super.onInterceptTouchEvent(ev);
                }

                @Override
                protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                    super.onLayout(changed, left, top, right, bottom);
                    if (onLayoutListener != null) {
                        onLayoutListener.run();
                    }
                }
            };
        }

        @Override
        public void setOnDispatchTouchEventInterceptor(ITouchInterceptor touchInterceptor) {
            dispatchInterceptor = touchInterceptor;
        }

        @Override
        public void setOnInterceptTouchEventInterceptor(ITouchInterceptor touchInterceptor) {
            interceptInterceptor = touchInterceptor;
        }

        @Override
        public void setOnLayoutListener(Runnable callback) {
            onLayoutListener = callback;
        }

        @Override
        public View getView() {
            return view;
        }

        @Override
        public void getMapAsync(Consumer<IMap> callback) {
            if (callback != null) {
                callback.accept(new StubMapImpl());
            }
        }

        @Override
        public GLSurfaceView getGlSurfaceView() {
            return null;
        }

        @Override
        public void onPause() {
        }

        @Override
        public void onResume() {
        }

        @Override
        public void onCreate(Bundle savedInstance) {
        }

        @Override
        public void onDestroy() {
        }

        @Override
        public void onLowMemory() {
        }
    }

    public final static class StubCameraUpdate implements ICameraUpdate {
        private final LatLng target;
        private final float zoom;

        private StubCameraUpdate(LatLng target, float zoom) {
            this.target = target;
            this.zoom = zoom;
        }
    }

    public final static class StubMapStyleOptions implements IMapStyleOptions {
    }
}
