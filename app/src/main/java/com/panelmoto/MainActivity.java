package com.panelmoto;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.app.role.RoleManager;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.util.Base64;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.TextView;
import android.widget.Toast;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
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
    private float smoothedKmh = 0f;
    private boolean hasSmoothed = false;
    private WindowManager windowManager;
    private TextView overlayButton;
    private WindowManager.LayoutParams overlayParams;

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
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);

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
        hideOverlayButton();
        sendOverlayState();
        js("window.onHomeState && window.onHomeState("
                + new Bridge().isDefaultHome() + ")");
        web.onResume();
        startLocation();
        sendBattery();
        handler.postDelayed(batteryCheck, 30000);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 4711 && web != null) {
            web.evaluateJavascript("window.onHomeState && window.onHomeState("
                    + new Bridge().isDefaultHome() + ")", null);
        }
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
        boolean gpsOn = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER);
        boolean netOn = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        if (!gpsOn && !netOn) {
            js("window.onGpsState && window.onGpsState('Activa el GPS del móvil')");
            return;
        }
        try {
            if (gpsOn) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, this);
            }
            if (netOn) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f, this);
            }
            listening = true;
            lastFix = System.currentTimeMillis();
            handler.postDelayed(staleCheck, 2000);
            // Arranque rápido con la última ubicación conocida mientras llega la primera lectura.
            Location last = null;
            if (gpsOn) {
                last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            }
            if (last == null && netOn) {
                last = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            }
            if (last != null && System.currentTimeMillis() - last.getTime() < 120000) {
                onLocationChanged(last);
            }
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
        float accuracy = location.hasAccuracy() ? location.getAccuracy() : 999f;
        boolean fromGps = LocationManager.GPS_PROVIDER.equals(location.getProvider());
        // Lecturas de red muy imprecisas solo sirven si no hay GPS todavía.
        if (!fromGps && lastLocation != null
                && LocationManager.GPS_PROVIDER.equals(lastLocation.getProvider())
                && System.currentTimeMillis() - lastFix < 4000) {
            return;
        }
        lastFix = System.currentTimeMillis();

        float rawKmh = location.hasSpeed() ? location.getSpeed() * 3.6f : 0f;
        // Sin velocidad del sensor: estimar por desplazamiento entre lecturas buenas.
        if (!location.hasSpeed() && lastLocation != null) {
            long dt = location.getTime() - lastLocation.getTime();
            if (dt >= 400 && dt <= 3000 && accuracy <= 25f) {
                rawKmh = lastLocation.distanceTo(location) / (dt / 1000f) * 3.6f;
            }
        }
        // Zona muerta: parado o casi parado marca 0, sin deriva de interiores.
        if (rawKmh < 4f || accuracy > 40f) {
            rawKmh = 0f;
        }
        // Suavizado: la aguja no salta con cada lectura.
        if (!hasSmoothed) {
            smoothedKmh = rawKmh;
            hasSmoothed = true;
        } else if (rawKmh == 0f) {
            smoothedKmh = smoothedKmh * 0.4f;
            if (smoothedKmh < 2f) {
                smoothedKmh = 0f;
            }
        } else {
            smoothedKmh = smoothedKmh * 0.55f + rawKmh * 0.45f;
        }
        float kmh = smoothedKmh < 2f ? 0f : smoothedKmh;

        // Distancia acumulada: solo en movimiento claro, con buena precisión
        // y sin saltos imposibles del GPS.
        if (lastLocation != null && rawKmh >= 5f && accuracy <= 25f) {
            float delta = lastLocation.distanceTo(location);
            if (delta > 0 && delta < 100f) {
                totalDistanceM += delta;
            }
        }
        if (accuracy <= 50f) {
            lastLocation = location;
        }
        float bearing = location.hasBearing() && kmh > 5f ? location.getBearing() : -1f;
        js(String.format(Locale.US,
                "window.onSpeed && window.onSpeed(%.1f, %.1f, %.1f, %.6f, %.6f, %.1f)",
                kmh, totalDistanceM, bearing,
                location.getLatitude(), location.getLongitude(), accuracy));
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
            // Botón flotante para regresar al panel desde Maps/Waze/etc.
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    showOverlayButton();
                }
            }, 600);
        } catch (Exception ignored) {
            // Sin app que lo maneje: no hacemos nada.
        }
    }

    private void openUrl(String url) {
        if (url != null && url.startsWith("https://")) {
            launch(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        }
    }


    // ---- Botón flotante de regreso al panel ----

    private boolean overlayGranted() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || Settings.canDrawOverlays(this);
    }

    private void sendOverlayState() {
        js("window.onOverlayState && window.onOverlayState(" + overlayGranted() + ")");
    }

    private void showOverlayButton() {
        try {
            if (!overlayGranted() || overlayButton != null) {
                return;
            }
            TextView btn = new TextView(this);
            btn.setText("\u2302 Panel");
            btn.setTextColor(Color.WHITE);
            btn.setTextSize(16);
            btn.setPadding(36, 22, 36, 22);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(235, 10, 132, 255));
            bg.setCornerRadius(60f);
            btn.setBackground(bg);

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            overlayParams = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT);
            overlayParams.gravity = Gravity.TOP | Gravity.START;
            overlayParams.x = 24;
            overlayParams.y = 140;

            btn.setOnTouchListener(new View.OnTouchListener() {
                private int startX, startY;
                private float touchX, touchY;
                private boolean moved;

                @Override
                public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            startX = overlayParams.x;
                            startY = overlayParams.y;
                            touchX = e.getRawX();
                            touchY = e.getRawY();
                            moved = false;
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            int dx = (int) (e.getRawX() - touchX);
                            int dy = (int) (e.getRawY() - touchY);
                            if (Math.abs(dx) > 12 || Math.abs(dy) > 12) {
                                moved = true;
                            }
                            overlayParams.x = startX + dx;
                            overlayParams.y = startY + dy;
                            try {
                                windowManager.updateViewLayout(overlayButton, overlayParams);
                            } catch (Exception ignored) {
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                            if (!moved) {
                                bringPanelToFront();
                            }
                            return true;
                        default:
                            return false;
                    }
                }
            });

            overlayButton = btn;
            windowManager.addView(btn, overlayParams);
        } catch (Exception ignored) {
            overlayButton = null;
        }
    }

    private void hideOverlayButton() {
        try {
            if (overlayButton != null) {
                windowManager.removeView(overlayButton);
            }
        } catch (Exception ignored) {
        }
        overlayButton = null;
    }

    private void bringPanelToFront() {
        hideOverlayButton();
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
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

        /** Pide el permiso de mostrar sobre otras apps para el botón flotante. */
        @JavascriptInterface
        public void requestOverlay() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (overlayGranted()) {
                        sendOverlayState();
                        return;
                    }
                    try {
                        Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName()));
                        startActivity(i);
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public boolean overlayGrantedJs() {
            return overlayGranted();
        }


        /** Todas las apps que se pueden abrir, como JSON [{name, pkg}] ordenado. */
        @JavascriptInterface
        public String getLaunchableApps() {
            try {
                Intent main = new Intent(Intent.ACTION_MAIN);
                main.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> list = getPackageManager()
                        .queryIntentActivities(main, 0);
                List<JSONObject> apps = new ArrayList<>();
                List<String> seen = new ArrayList<>();
                for (ResolveInfo ri : list) {
                    String pkg = ri.activityInfo.packageName;
                    if (pkg.equals(getPackageName()) || seen.contains(pkg)) {
                        continue;
                    }
                    seen.add(pkg);
                    JSONObject o = new JSONObject();
                    o.put("name", ri.loadLabel(getPackageManager()).toString());
                    o.put("pkg", pkg);
                    apps.add(o);
                }
                Collections.sort(apps, new Comparator<JSONObject>() {
                    @Override
                    public int compare(JSONObject a, JSONObject b) {
                        return a.optString("name").compareToIgnoreCase(b.optString("name"));
                    }
                });
                JSONArray arr = new JSONArray();
                for (JSONObject o : apps) {
                    arr.put(o);
                }
                return arr.toString();
            } catch (Exception e) {
                return "[]";
            }
        }

        /** Icono de una app como PNG en base64, para el cajón de apps. */
        @JavascriptInterface
        public String getAppIcon(String pkg) {
            try {
                Drawable d = getPackageManager().getApplicationIcon(pkg);
                int size = 96;
                Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bmp);
                d.setBounds(0, 0, size, size);
                d.draw(canvas);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
                return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        /** ¿Panel Moto ya es la pantalla de inicio? */
        @JavascriptInterface
        public boolean isDefaultHome() {
            try {
                Intent home = new Intent(Intent.ACTION_MAIN);
                home.addCategory(Intent.CATEGORY_HOME);
                ResolveInfo ri = getPackageManager()
                        .resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
                return ri != null && getPackageName().equals(ri.activityInfo.packageName);
            } catch (Exception e) {
                return false;
            }
        }

        /** Pide a Android ser la pantalla de inicio (launcher). */
        @JavascriptInterface
        public void requestHome() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    // La petición de rol debe lanzarse esperando resultado;
                    // con startActivity a secas algunos teléfonos la ignoran.
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            RoleManager rm = (RoleManager) getSystemService(ROLE_SERVICE);
                            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME)
                                    && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                                Toast.makeText(MainActivity.this,
                                        "Elige Panel Moto como pantalla de inicio",
                                        Toast.LENGTH_LONG).show();
                                startActivityForResult(
                                        rm.createRequestRoleIntent(RoleManager.ROLE_HOME), 4711);
                                return;
                            }
                        }
                    } catch (Exception ignored) {
                    }
                    // Respaldo: abrir directo el ajuste de pantalla de inicio.
                    try {
                        Toast.makeText(MainActivity.this,
                                "Elige Panel Moto en Aplicación de inicio",
                                Toast.LENGTH_LONG).show();
                        startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
                    } catch (Exception ignored) {
                        try {
                            startActivity(new Intent(Settings.ACTION_SETTINGS));
                        } catch (Exception ignored2) {
                        }
                    }
                }
            });
        }

        /** Abre el ajuste de pantalla de inicio (para volver al launcher original). */
        @JavascriptInterface
        public void openHomeSettings() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(MainActivity.this,
                                "Elige tu launcher original en Aplicación de inicio",
                                Toast.LENGTH_LONG).show();
                        startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
                    } catch (Exception ignored) {
                        try {
                            startActivity(new Intent(Settings.ACTION_SETTINGS));
                        } catch (Exception ignored2) {
                        }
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
