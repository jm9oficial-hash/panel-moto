package com.panelmoto;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.Locale;

/**
 * Muestra el panel (assets/index.html) en un WebView y le da lo que una web no puede:
 * velocidad por GPS, pantalla siempre encendida y apertura directa de otras apps.
 */
public class MainActivity extends Activity implements LocationListener {

    private static final int REQ_LOCATION = 1;
    private static final long STALE_MS = 5000;
    private static final String MAPS_PKG = "com.google.android.apps.maps";

    private WebView web;
    private LocationManager locationManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean listening = false;
    private long lastFix = 0;
    private Location lastLocation = null;
    private double totalDistanceM = 0;

    private final Runnable staleCheck = new Runnable() {
        @Override
        public void run() {
            if (listening && System.currentTimeMillis() - lastFix > STALE_MS) {
                js("window.onSpeed && window.onSpeed(null)");
            }
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);

        web = new WebView(this);
        setContentView(web);
        hideSystemBars();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        // Sin viewport ancho: la página se maqueta al ancho real de la pantalla,
        // si no, en horizontal el panel se sale por la derecha.
        s.setUseWideViewPort(false);
        s.setLoadWithOverviewMode(false);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith("file:///android_asset/")) {
                    return false;
                }
                openUrl(url);
                return true;
            }
        });
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        startLocation();
        sendBattery();
        handler.postDelayed(batteryCheck, 30000);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemBars();
        }
    }

    /** Pantalla completa tipo CarPlay: sin barras de estado ni de navegación. */
    private void hideSystemBars() {
        try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
        } catch (Exception ignored) {
            // Si el fabricante no deja ocultar las barras, el panel abre igual.
        }
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(batteryCheck);
        stopLocation();
        web.onPause();
        super.onPause();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (web.canGoBack()) {
            web.goBack();
        } else {
            moveTaskToBack(true);
        }
    }

    // ---- GPS ----

    private void startLocation() {
        if (listening) {
            return;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION);
            return;
        }
        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            js("window.onGpsState && window.onGpsState('Activa el GPS del móvil')");
            return;
        }
        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this);
            listening = true;
            lastFix = System.currentTimeMillis();
            handler.postDelayed(staleCheck, 2000);
        } catch (SecurityException e) {
            js("window.onGpsState && window.onGpsState('Permiso de ubicación denegado')");
        }
    }

    private void stopLocation() {
        if (listening) {
            locationManager.removeUpdates(this);
            listening = false;
        }
        handler.removeCallbacks(staleCheck);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOCATION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startLocation();
            } else {
                js("window.onGpsState && window.onGpsState('Permiso de ubicación denegado')");
            }
        }
    }

    @Override
    public void onLocationChanged(Location location) {
        lastFix = System.currentTimeMillis();
        float kmh = location.hasSpeed() ? location.getSpeed() * 3.6f : 0f;
        if (kmh < 2f) {
            kmh = 0f;
        }
        // Distancia acumulada: solo en movimiento y sin saltos imposibles del GPS.
        if (lastLocation != null && kmh >= 3f) {
            float delta = lastLocation.distanceTo(location);
            if (delta > 0 && delta < 100f) {
                totalDistanceM += delta;
            }
        }
        lastLocation = location;
        float bearing = location.hasBearing() ? location.getBearing() : -1f;
        js(String.format(Locale.US,
                "window.onSpeed && window.onSpeed(%.1f, %.1f, %.1f)",
                kmh, totalDistanceM, bearing));
    }

    private final Runnable batteryCheck = new Runnable() {
        @Override
        public void run() {
            sendBattery();
            handler.postDelayed(this, 30000);
        }
    };

    private void sendBattery() {
        try {
            Intent battery = registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery == null) {
                return;
            }
            int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            if (level >= 0 && scale > 0) {
                int pct = Math.round(level * 100f / scale);
                js("window.onBattery && window.onBattery(" + pct + ", " + charging + ")");
            }
        } catch (Exception ignored) {
            // Sin dato de batería el panel sigue funcionando.
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onProviderDisabled(String provider) {
        js("window.onGpsState && window.onGpsState('Activa el GPS del móvil')");
    }

    // ---- Utilidades ----

    private void js(final String code) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (web != null) {
                    web.evaluateJavascript(code, null);
                }
            }
        });
    }

    private void launch(Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception ignored) {
            // Sin app que lo maneje: no hacemos nada.
        }
    }

    private void openUrl(String url) {
        if (url != null && url.startsWith("https://")) {
            launch(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        }
    }

    // ---- Puente JavaScript: window.Android ----

    private class Bridge {

        /** Abre la app con ese paquete; si no está instalada, abre la dirección web. */
        @JavascriptInterface
        public void openApp(final String pkg, final String fallbackUrl) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
                    if (i != null) {
                        launch(i);
                    } else {
                        openUrl(fallbackUrl);
                    }
                }
            });
        }

        /** Inicia la navegación en Google Maps en modo moto. */
        @JavascriptInterface
        public void navigate(final String destination) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    String q = Uri.encode(destination == null ? "" : destination);
                    Intent i = new Intent(Intent.ACTION_VIEW,
                            Uri.parse("google.navigation:q=" + q + "&mode=l"));
                    i.setPackage(MAPS_PKG);
                    if (i.resolveActivity(getPackageManager()) != null) {
                        launch(i);
                    } else {
                        openUrl("https://www.google.com/maps/dir/?api=1&destination=" + q
                                + "&travelmode=two-wheeler");
                    }
                }
            });
        }

        /** Abre el marcador del teléfono. */
        @JavascriptInterface
        public void openDialer() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    launch(new Intent(Intent.ACTION_DIAL));
                }
            });
        }
    }
}
