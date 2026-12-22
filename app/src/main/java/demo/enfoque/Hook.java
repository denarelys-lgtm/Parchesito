package demo.enfoque;

import android.app.*;
import android.content.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import de.robv.android.xposed.*;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;
import java.lang.ref.WeakReference;
import java.time.LocalDate;

public class Hook implements IXposedHookLoadPackage {
  private final Handler handler = new Handler(Looper.getMainLooper());
  private WeakReference<Activity> current = new WeakReference<>(null);
  private volatile SharedPreferences prefs;
  private long last, snoozeUntil;
  private boolean allowBuy, limitShown;

  private final Runnable tick = new Runnable() {
    public void run() {
      Activity a = current.get();
      if (a == null || prefs == null) return;
      count();
      int limit = prefs.getInt("limit", 60);
      if (limit > 0 && used() >= limit * 60000L && System.currentTimeMillis() > snoozeUntil) limitDialog(a);
      handler.postDelayed(this, 5000);
    }
  };

  public void handleLoadPackage(LoadPackageParam p) {
    if (!"com.sgiggle.production".equals(p.packageName)) return;

    // Carga las preferencias antes de que Tango consulte sus banderas de funciones.
    XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
      protected void afterHookedMethod(MethodHookParam m) {
        Context base = (Context) m.args[0];
        prefs = base.getSharedPreferences("modo_enfoque", Context.MODE_PRIVATE);
      }
    });

    // Activa funciones existentes de Tango; no crea efectos de cámara ficticios.
    try {
      XposedHelpers.findAndHookMethod("com.sgiggle.app.config.ConfigValuesProvider",
          p.classLoader, "getBooleanSnapshot", String.class, boolean.class, new XC_MethodHook() {
        protected void afterHookedMethod(MethodHookParam m) {
          SharedPreferences sp = prefs;
          if (sp == null) return;
          String key = (String) m.args[0];
          if (sp.getBoolean("backgrounds", false)
              && ("live.effects.background.enabled".equals(key)
                  || "live.effects.background.categories.enabled".equals(key))) {
            m.setResult(true);
          } else if (sp.getBoolean("skin", false)
              && "live.effects.banuba.perf.faceskin.enabled".equals(key)) {
            m.setResult(true);
          }
        }
      });
    } catch (Throwable t) {
      XposedBridge.log("Modo enfoque: no se pudo enganchar ConfigValuesProvider: " + t);
    }

    XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
      protected void afterHookedMethod(MethodHookParam m) {
        Activity a = (Activity) m.thisObject;
        if (prefs == null) prefs = a.getSharedPreferences("modo_enfoque", 0);
        current = new WeakReference<>(a);
        last = SystemClock.elapsedRealtime();
        addButton(a);
        refresh(a);
        handler.removeCallbacks(tick);
        handler.post(tick);
      }
    });

    XposedHelpers.findAndHookMethod(Activity.class, "onPause", new XC_MethodHook() {
      protected void beforeHookedMethod(MethodHookParam m) {
        if (current.get() != m.thisObject || prefs == null) return;
        count();
        handler.removeCallbacks(tick);
        current.clear();
      }
    });

    // Pausa antes de abrir la compra de Google Play
    XposedHelpers.findAndHookMethod(Activity.class, "startActivityForResult",
        Intent.class, int.class, Bundle.class, new XC_MethodHook() {
      protected void beforeHookedMethod(MethodHookParam m) {
        Intent i = (Intent) m.args[0];
        if (allowBuy || prefs == null || !prefs.getBoolean("confirm", true)
            || i == null || i.getComponent() == null
            || !i.getComponent().getClassName().contains("billingclient.api.ProxyBillingActivity")) return;
        Activity a = (Activity) m.thisObject;
        int code = (int) m.args[1];
        Bundle options = (Bundle) m.args[2];
        m.setResult(null);
        new AlertDialog.Builder(a)
            .setTitle("¿Quieres comprar?")
            .setMessage("Tómate un momento antes de gastar.")
            .setNegativeButton("No comprar", null)
            .setPositiveButton("Continuar", (d, w) -> {
              allowBuy = true;
              try { a.startActivityForResult(i, code, options); }
              finally { allowBuy = false; }
            }).show();
      }
    });
  }

  private String today() { return "used_" + LocalDate.now(); }
  private long used() { return prefs.getLong(today(), 0); }

  private void count() {
    long now = SystemClock.elapsedRealtime();
    prefs.edit().putLong(today(), used() + now - last).apply();
    last = now;
  }

  private void limitDialog(Activity a) {
    if (limitShown || a.isFinishing()) return;
    limitShown = true;
    new AlertDialog.Builder(a)
        .setTitle("Llegaste a tu límite de hoy")
        .setCancelable(false)
        .setPositiveButton("Cerrar app", (d, w) -> a.finishAffinity())
        .setNegativeButton("5 minutos más",
            (d, w) -> snoozeUntil = System.currentTimeMillis() + 300000)
        .setOnDismissListener(d -> limitShown = false)
        .show();
  }

  private void refresh(Activity a) {
    WindowManager.LayoutParams lp = a.getWindow().getAttributes();
    lp.preferredRefreshRate = prefs.getBoolean("hz", false) ? 120f : 0f;
    a.getWindow().setAttributes(lp);
  }

  private void addButton(Activity a) {
    ViewGroup root = a.findViewById(android.R.id.content);
    if (root == null || root.findViewWithTag("enfoque") != null) return;
    Button b = new Button(a);
    b.setTag("enfoque");
    b.setText("⚙");
    b.setContentDescription("Abrir Modo enfoque");
    b.setAlpha(0.7f);
    int size = (int) (48 * a.getResources().getDisplayMetrics().density);
    root.addView(b, new FrameLayout.LayoutParams(size, size, Gravity.START | Gravity.CENTER_VERTICAL));
    b.setOnClickListener(v -> panel(a));
  }

  private void panel(Activity a) {
    int[] limits = {0, 30, 60, 120};
    String[] items = {
        "Límite diario: " + prefs.getInt("limit", 60) + " min (0 = sin límite)",
        "Confirmar compras: " + (prefs.getBoolean("confirm", true) ? "sí" : "no"),
        "Pedir 120 Hz: " + (prefs.getBoolean("hz", false) ? "sí" : "no"),
        "Efectos de fondo Tango: " + (prefs.getBoolean("backgrounds", false) ? "sí" : "no"),
        "Mejora de piel Banuba: " + (prefs.getBoolean("skin", false) ? "sí" : "no")};
    new AlertDialog.Builder(a)
        .setTitle("Modo enfoque. Hoy: " + used() / 60000 + " min")
        .setItems(items, (d, which) -> {
          SharedPreferences.Editor e = prefs.edit();
          if (which == 0) {
            int next = 0, now = prefs.getInt("limit", 60);
            for (int k = 0; k < limits.length; k++)
              if (limits[k] == now) next = limits[(k + 1) % limits.length];
            e.putInt("limit", next);
          } else if (which == 1) {
            e.putBoolean("confirm", !prefs.getBoolean("confirm", true));
          } else if (which == 2) {
            e.putBoolean("hz", !prefs.getBoolean("hz", false));
          } else if (which == 3) {
            e.putBoolean("backgrounds", !prefs.getBoolean("backgrounds", false));
          } else {
            e.putBoolean("skin", !prefs.getBoolean("skin", false));
          }
          e.apply();
          refresh(a);
          if (which >= 3) {
            Toast.makeText(a, "Cierra y vuelve a abrir Tango para aplicar los efectos.", Toast.LENGTH_LONG).show();
          }
          panel(a);
        })
        .setPositiveButton("Listo", null)
        .show();
  }
}
