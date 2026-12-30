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
import android.widget.ImageView;
import android.widget.LinearLayout;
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
    private static final long STALE_MS = 12000;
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
    private View overlayButton;
    private TextView dockSpeed;
    private TextView dockBatt;
    private float dockScale = 1f;
    private WindowManager.LayoutParams overlayParams;

    private final Runnable staleCheck = new Runnable() {
        @Override
        public void run() {
            if (listening && System.currentTimeMillis() - lastFix > STALE_MS) {
                if (dockSpeed != null) {
                    dockSpeed.setText("--");
                }
                js("window.onSpeed && window.onSpeed(null)");
            }
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Dibujar hasta el borde, tambien sobre la zona del notch (Motorola, etc.)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowManager.LayoutParams attrs = getWindow().getAttributes();
            attrs.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            getWindow().setAttributes(attrs);
        } else if (android.os.Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams attrs = getWindow().getAttributes();
            attrs.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(attrs);
        }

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
        if (requestCode == 4712 && resultCode == RESULT_OK && data != null
                && data.getData() != null && web != null) {
            try {
                java.io.InputStream in = getContentResolver().openInputStream(data.getData());
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while (in != null && (n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > 8 * 1024 * 1024) break;
                }
                if (in != null) in.close();
                String json = out.toString("UTF-8");
                web.evaluateJavascript("window.onRestoreBackup && window.onRestoreBackup("
                        + JSONObject.quote(json) + ")", null);
            } catch (Exception e) {
                Toast.makeText(this, "No se pudo leer el respaldo", Toast.LENGTH_LONG).show();
            }
        }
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
        if (!canDrawOverlays()) {
            stopLocation();
        }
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
        if (dockSpeed != null) {
            dockSpeed.setText(String.valueOf(Math.round(kmh)));
        }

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
            // Barra lateral para cambiar de app o regresar al panel desde Maps/Waze/etc.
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


    // ---- Barra lateral flotante tipo CarPlay ----

    private boolean overlayGranted() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || Settings.canDrawOverlays(this);
    }

    private void sendOverlayState() {
        js("window.onOverlayState && window.onOverlayState(" + overlayGranted() + ")");
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** dp escalado segun la altura util: la barra cabe en cualquier celular. */
    private int sdp(int v) {
        return Math.max(1, Math.round(dp(v) * dockScale));
    }

    private GradientDrawable roundedBg(int color, float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp((int) radiusDp));
        return bg;
    }

    private final Runnable dockClock = new Runnable() {
        @Override
        public void run() {
            updateDockClock();
            if (overlayButton != null) {
                handler.postDelayed(this, 20000);
            }
        }
    };

    private void updateDockClock() {
        if (dockBatt != null) {
            try {
                Intent b = registerReceiver(null,
                        new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (b != null) {
                    int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                    int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                    if (level >= 0 && scale > 0) {
                        dockBatt.setText(Math.round(level * 100f / scale) + "%");
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** Accesos elegidos en el panel (guardados); por defecto Mapas/música/mensajes. */
    private String[] dockPackages() {
        String[] pkgs = {MAPS_PKG, "com.spotify.music", "com.whatsapp"};
        try {
            String saved = getSharedPreferences("panelmoto", MODE_PRIVATE)
                    .getString("dockApps", null);
            if (saved != null) {
                JSONArray arr = new JSONArray(saved);
                for (int i = 0; i < Math.min(3, arr.length()); i++) {
                    String pkg = arr.optString(i, "");
                    if (!pkg.isEmpty()) {
                        pkgs[i] = pkg;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return pkgs;
    }

    private String dockFallbackUrl(String pkg) {
        if ("com.google.android.apps.maps".equals(pkg)) return "https://www.google.com/maps";
        if ("com.waze".equals(pkg)) return "https://www.waze.com/live-map";
        if ("com.spotify.music".equals(pkg)) return "https://open.spotify.com";
        if ("com.google.android.apps.youtube.music".equals(pkg)) return "https://music.youtube.com";
        if ("com.google.android.apps.podcasts".equals(pkg)) return "https://podcasts.google.com";
        if ("com.whatsapp".equals(pkg)) return "https://web.whatsapp.com";
        if ("org.telegram.messenger".equals(pkg)) return "https://web.telegram.org";
        if ("com.facebook.orca".equals(pkg)) return "https://www.messenger.com";
        return null;
    }

    private void launchFromDock(String pkg, String fallbackUrl) {
        Intent i = pkg != null ? getPackageManager().getLaunchIntentForPackage(pkg) : null;
        if (i != null) {
            launch(i);
        } else if (fallbackUrl != null) {
            openUrl(fallbackUrl);
        }
    }

    /** Icono de la barra: icono real de la app si existe; si no, un símbolo. */
    private View dockIcon(String pkg, String symbol, final String fallbackUrl) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sdp(48), sdp(48));
        lp.topMargin = sdp(6);
        lp.bottomMargin = sdp(6);
        View v;
        Drawable icon = null;
        try {
            if (pkg != null) {
                icon = getPackageManager().getApplicationIcon(pkg);
            }
        } catch (Exception ignored) {
        }
        if (icon != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            iv.setPadding(sdp(5), sdp(5), sdp(5), sdp(5));
            iv.setBackground(roundedBg(Color.argb(38, 255, 255, 255), 14));
            v = iv;
        } else {
            TextView tv = new TextView(this);
            tv.setText(symbol);
            tv.setTextSize(24 * dockScale);
            tv.setGravity(Gravity.CENTER);
            tv.setBackground(roundedBg(Color.argb(38, 255, 255, 255), 14));
            v = tv;
        }
        v.setLayoutParams(lp);
        final String p = pkg;
        v.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                launchFromDock(p, fallbackUrl);
            }
        });
        return v;
    }

    /**
     * Barra lateral tipo CarPlay sobre otras apps: hora, batería, accesos
     * directos y regreso al panel. Se puede colapsar a una pestaña angosta
     * para recuperar la pantalla completa de Maps/Waze.
     */
    private void showOverlayButton() {
        try {
            if (!overlayGranted() || overlayButton != null) {
                return;
            }
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            float heightDp = Math.min(dm.widthPixels, dm.heightPixels) / dm.density;
            dockScale = Math.max(0.68f, Math.min(1f, heightDp / 440f));
            final LinearLayout dock = new LinearLayout(this);
            dock.setOrientation(LinearLayout.VERTICAL);
            dock.setBackgroundColor(Color.argb(242, 13, 20, 32));

            final LinearLayout full = new LinearLayout(this);
            full.setOrientation(LinearLayout.VERTICAL);
            full.setGravity(Gravity.CENTER_HORIZONTAL);
            full.setPadding(0, sdp(12), 0, sdp(12));

            dockSpeed = new TextView(this);
            dockSpeed.setTextColor(Color.WHITE);
            dockSpeed.setTextSize(21 * dockScale);
            dockSpeed.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            dockSpeed.setGravity(Gravity.CENTER);
            dockSpeed.setText("--");
            full.addView(dockSpeed);

            TextView dockSpeedUnit = new TextView(this);
            dockSpeedUnit.setTextColor(Color.rgb(147, 162, 184));
            dockSpeedUnit.setTextSize(9 * dockScale);
            dockSpeedUnit.setGravity(Gravity.CENTER);
            dockSpeedUnit.setText("km/h");
            full.addView(dockSpeedUnit);

            dockBatt = new TextView(this);
            dockBatt.setTextColor(Color.rgb(147, 162, 184));
            dockBatt.setTextSize(11 * dockScale);
            dockBatt.setGravity(Gravity.CENTER);
            full.addView(dockBatt);

            View spacerTop = new View(this);
            spacerTop.setLayoutParams(new LinearLayout.LayoutParams(sdp(1), sdp(16)));
            full.addView(spacerTop);

            String[] dockPkgs = dockPackages();
            String[] dockSymbols = {"\uD83D\uDDFA", "\uD83C\uDFB5", "\uD83D\uDCAC"};
            for (int i = 0; i < 3; i++) {
                full.addView(dockIcon(dockPkgs[i], dockSymbols[i], dockFallbackUrl(dockPkgs[i])));
            }

            // Teléfono: icono del marcador del sistema si se puede resolver.
            String dialerPkg = null;
            try {
                ResolveInfo ri = getPackageManager().resolveActivity(
                        new Intent(Intent.ACTION_DIAL), PackageManager.MATCH_DEFAULT_ONLY);
                if (ri != null && ri.activityInfo != null) {
                    dialerPkg = ri.activityInfo.packageName;
                }
            } catch (Exception ignored) {
            }
            View phone = dockIcon(dialerPkg, "\uD83D\uDCDE", null);
            phone.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    launch(new Intent(Intent.ACTION_DIAL));
                }
            });
            full.addView(phone);

            View spacer = new View(this);
            spacer.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
            full.addView(spacer);

            final TextView handle = new TextView(this);
            handle.setText("\u203A");
            handle.setTextColor(Color.WHITE);
            handle.setTextSize(22 * dockScale);
            handle.setGravity(Gravity.CENTER);
            handle.setVisibility(View.GONE);

            TextView collapse = new TextView(this);
            collapse.setText("\u2039");
            collapse.setTextColor(Color.rgb(147, 162, 184));
            collapse.setTextSize(22 * dockScale);
            collapse.setGravity(Gravity.CENTER);
            collapse.setLayoutParams(new LinearLayout.LayoutParams(sdp(48), sdp(40)));
            collapse.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    full.setVisibility(View.GONE);
                    handle.setVisibility(View.VISIBLE);
                    overlayParams.width = dp(24);
                    try {
                        windowManager.updateViewLayout(overlayButton, overlayParams);
                    } catch (Exception ignored) {
                    }
                }
            });
            full.addView(collapse);

            TextView home = new TextView(this);
            home.setText("\u2302");
            home.setTextColor(Color.WHITE);
            home.setTextSize(26 * dockScale);
            home.setGravity(Gravity.CENTER);
            home.setBackground(roundedBg(Color.argb(235, 10, 132, 255), 14));
            LinearLayout.LayoutParams homeLp = new LinearLayout.LayoutParams(sdp(48), sdp(48));
            homeLp.topMargin = sdp(6);
            homeLp.bottomMargin = sdp(6);
            home.setLayoutParams(homeLp);
            home.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    bringPanelToFront();
                }
            });
            full.addView(home);

            handle.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    handle.setVisibility(View.GONE);
                    full.setVisibility(View.VISIBLE);
                    overlayParams.width = sdp(68);
                    try {
                        windowManager.updateViewLayout(overlayButton, overlayParams);
                    } catch (Exception ignored) {
                    }
                }
            });

            dock.addView(full, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT));
            dock.addView(handle, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT));

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            overlayParams = new WindowManager.LayoutParams(
                    sdp(68),
                    WindowManager.LayoutParams.MATCH_PARENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                overlayParams.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            }
            overlayParams.gravity = Gravity.TOP | Gravity.START;
            overlayParams.x = 0;
            overlayParams.y = 0;

            overlayButton = dock;
            windowManager.addView(dock, overlayParams);
            try {
                Intent svc = new Intent(this, PanelService.class);
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
            } catch (Exception ignored) {
            }
            startLocation();
            updateDockClock();
            handler.removeCallbacks(dockClock);
            handler.postDelayed(dockClock, 20000);
        } catch (Exception ignored) {
            overlayButton = null;
        }
    }

    private boolean canDrawOverlays() {
        return android.os.Build.VERSION.SDK_INT < 23
                || android.provider.Settings.canDrawOverlays(this);
    }

    private void hideOverlayButton() {
        try {
            stopService(new Intent(this, PanelService.class));
        } catch (Exception ignored) {
        }
        handler.removeCallbacks(dockClock);
        try {
            if (overlayButton != null) {
                windowManager.removeView(overlayButton);
            }
        } catch (Exception ignored) {
        }
        overlayButton = null;
        dockSpeed = null;
        dockBatt = null;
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

        /** Control de musica: sesion activa si hay permiso, teclas si no. */
        @JavascriptInterface
        public void musicControl(String action) {
            runOnUiThread(() -> {
                try {
                    android.media.session.MediaController controller = activeMusicController();
                    if (controller != null) {
                        android.media.session.MediaController.TransportControls tc =
                                controller.getTransportControls();
                        if ("next".equals(action)) tc.skipToNext();
                        else if ("prev".equals(action)) tc.skipToPrevious();
                        else {
                            android.media.session.PlaybackState st = controller.getPlaybackState();
                            boolean playing = st != null && st.getState()
                                    == android.media.session.PlaybackState.STATE_PLAYING;
                            if (playing) tc.pause(); else tc.play();
                        }
                        return;
                    }
                } catch (Exception ignored) {
                }
                try {
                    android.media.AudioManager am = (android.media.AudioManager)
                            getSystemService(AUDIO_SERVICE);
                    int code = "next".equals(action) ? android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                            : "prev".equals(action) ? android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                            : android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
                    long now = android.os.SystemClock.uptimeMillis();
                    am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now,
                            android.view.KeyEvent.ACTION_DOWN, code, 0));
                    am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now,
                            android.view.KeyEvent.ACTION_UP, code, 0));
                } catch (Exception ignored) {
                }
            });
        }

        /** Titulo/artista/estado de la musica activa, si hay permiso. */
        @JavascriptInterface
        public String getMusicInfo() {
            try {
                JSONObject o = new JSONObject();
                o.put("access", MediaListener.instance != null);
                android.media.session.MediaController controller = activeMusicController();
                if (controller == null) {
                    o.put("title", "");
                    return o.toString();
                }
                android.media.MediaMetadata md = controller.getMetadata();
                String title = md == null ? "" : md.getString(
                        android.media.MediaMetadata.METADATA_KEY_TITLE);
                String artist = md == null ? "" : md.getString(
                        android.media.MediaMetadata.METADATA_KEY_ARTIST);
                o.put("title", title == null ? "" : title);
                o.put("artist", artist == null ? "" : artist);
                android.media.session.PlaybackState st = controller.getPlaybackState();
                o.put("playing", st != null && st.getState()
                        == android.media.session.PlaybackState.STATE_PLAYING);
                o.put("pkg", controller.getPackageName());
                return o.toString();
            } catch (Exception e) {
                return "{\"access\":false,\"title\":\"\"}";
            }
        }

        /** Abre el ajuste de acceso a notificaciones para leer la musica. */
        @JavascriptInterface
        public void openMusicAccess() {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(
                            "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
                    Toast.makeText(MainActivity.this,
                            "Activa Panel Moto para ver la cancion", Toast.LENGTH_LONG).show();
                } catch (Exception ignored) {
                }
            });
        }

        private android.media.session.MediaController activeMusicController() {
            if (MediaListener.instance == null) {
                return null;
            }
            try {
                android.media.session.MediaSessionManager msm =
                        (android.media.session.MediaSessionManager)
                                getSystemService(MEDIA_SESSION_SERVICE);
                List<android.media.session.MediaController> sessions = msm.getActiveSessions(
                        new android.content.ComponentName(
                                MainActivity.this, MediaListener.class));
                android.media.session.MediaController fallback = null;
                for (android.media.session.MediaController c : sessions) {
                    android.media.session.PlaybackState st = c.getPlaybackState();
                    if (st != null && st.getState()
                            == android.media.session.PlaybackState.STATE_PLAYING) {
                        return c;
                    }
                    if (fallback == null) {
                        fallback = c;
                    }
                }
                return fallback;
            } catch (Exception e) {
                return null;
            }
        }

        /** Guarda el respaldo JSON en la carpeta Descargas. */
        @JavascriptInterface
        public void exportBackup(String json) {
            runOnUiThread(() -> {
                try {
                    String name = "panelmoto-respaldo-"
                            + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
                                    .format(new java.util.Date()) + ".json";
                    if (Build.VERSION.SDK_INT >= 29) {
                        android.content.ContentValues values = new android.content.ContentValues();
                        values.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name);
                        values.put(android.provider.MediaStore.Downloads.MIME_TYPE,
                                "application/json");
                        values.put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                                android.os.Environment.DIRECTORY_DOWNLOADS);
                        Uri uri = getContentResolver().insert(
                                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                        java.io.OutputStream out = getContentResolver().openOutputStream(uri);
                        out.write(json.getBytes("UTF-8"));
                        out.close();
                    } else {
                        java.io.File dir = android.os.Environment.getExternalStoragePublicDirectory(
                                android.os.Environment.DIRECTORY_DOWNLOADS);
                        java.io.FileOutputStream out =
                                new java.io.FileOutputStream(new java.io.File(dir, name));
                        out.write(json.getBytes("UTF-8"));
                        out.close();
                    }
                    Toast.makeText(MainActivity.this,
                            "Respaldo guardado en Descargas: " + name, Toast.LENGTH_LONG).show();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this,
                            "No se pudo guardar el respaldo", Toast.LENGTH_LONG).show();
                }
            });
        }

        /** Abre el selector para elegir el archivo de respaldo. */
        @JavascriptInterface
        public void importBackup() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    startActivityForResult(intent, 4712);
                } catch (Exception ignored) {
                }
            });
        }

        /** Paquete del marcador telefónico del sistema, para su icono. */
        @JavascriptInterface
        public String getDialerPackage() {
            try {
                ResolveInfo ri = getPackageManager().resolveActivity(
                        new Intent(Intent.ACTION_DIAL), PackageManager.MATCH_DEFAULT_ONLY);
                if (ri != null && ri.activityInfo != null) {
                    return ri.activityInfo.packageName;
                }
            } catch (Exception ignored) {
            }
            return "";
        }

        /** Guarda los accesos de la barra lateral elegidos en el panel. */
        @JavascriptInterface
        public void setDockApps(final String json) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        getSharedPreferences("panelmoto", MODE_PRIVATE)
                                .edit().putString("dockApps", json).apply();
                        if (overlayButton != null) {
                            hideOverlayButton();
                            showOverlayButton();
                        }
                    } catch (Exception ignored) {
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

        /** Lee el ID de Google Services Framework (solo local, no se envía ni se registra).
            Prueba las variantes conocidas del proveedor y, si ninguna da valor,
            devuelve el diagnóstico por variante. */
        @JavascriptInterface
        public String getGsfId() {
            StringBuilder diag = new StringBuilder();
            String v;
            v = tryGsf(Uri.parse("content://com.google.android.gsf.gservices"),
                    new String[]{"value"}, "name=?", new String[]{"android_id"}, "V1", diag);
            if (v != null) return v;
            v = tryGsf(Uri.parse("content://com.google.android.gsf.gservices"),
                    null, "name='android_id'", null, "V2", diag);
            if (v != null) return v;
            v = tryGsf(Uri.parse("content://com.google.android.gsf.gservices/android_id"),
                    null, null, null, "V3", diag);
            if (v != null) return v;
            v = tryGsf(Uri.parse("content://com.google.android.gsf.gservices"),
                    null, null, new String[]{"android_id"}, "V4", diag);
            if (v != null) return v;
            return "ERROR: sin ID. " + diag.toString().trim();
        }

        private String tryGsf(Uri uri, String[] projection, String selection,
                              String[] args, String tag, StringBuilder diag) {
            android.database.Cursor c = null;
            try {
                c = getContentResolver().query(uri, projection, selection, args, null);
                if (c == null) {
                    diag.append(tag).append(": cursor nulo. ");
                    return null;
                }
                if (!c.moveToFirst()) {
                    diag.append(tag).append(": 0 filas. ");
                    return null;
                }
                StringBuilder cols = new StringBuilder();
                for (int i = 0; i < c.getColumnCount(); i++) {
                    String name = c.getColumnName(i);
                    int type = c.getType(i);
                    String val = c.getString(i);
                    if (cols.length() > 0) cols.append(", ");
                    cols.append(name).append(" tipo=").append(type);
                    if (val == null) {
                        cols.append(" nulo");
                        continue;
                    }
                    String t = val.trim();
                    boolean digits = t.matches("[0-9]+");
                    boolean hex = t.matches("[0-9a-fA-F]+");
                    cols.append(" len=").append(t.length())
                            .append(digits ? " dígitos" : hex ? " hex" : " texto");
                    if (t.isEmpty() || "android_id".equals(t)) continue;
                    if (digits) {
                        try {
                            long n = Long.parseLong(t);
                            if (n != 0) return String.valueOf(n);
                        } catch (NumberFormatException e) {
                            return new java.math.BigInteger(t).toString();
                        }
                    } else if (hex && t.length() >= 8) {
                        // La página de Google espera el GSF ID en decimal.
                        return new java.math.BigInteger(t, 16).toString();
                    }
                }
                diag.append(tag).append(": fila sin valor útil [").append(cols).append("]. ");
                return null;
            } catch (Exception e) {
                diag.append(tag).append(": ").append(e.getClass().getSimpleName());
                if (e.getMessage() != null) diag.append(" - ").append(e.getMessage());
                diag.append(". ");
                return null;
            } finally {
                if (c != null) c.close();
            }
        }

        /** Copia texto al portapapeles del teléfono. */
        @JavascriptInterface
        public void copyText(final String text) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("Panel Moto", text));
                            Toast.makeText(MainActivity.this, "ID copiado", Toast.LENGTH_SHORT).show();
                        }
                    } catch (Exception ignored) {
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
