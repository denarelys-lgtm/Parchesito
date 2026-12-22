package demo.enfoque;

import android.app.*;
import android.content.*;
import android.os.*;
import android.net.Uri;
import android.view.*;
import android.widget.*;
import de.robv.android.xposed.*;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;
import java.lang.ref.WeakReference;
import java.time.LocalDate;

public class Hook implements IXposedHookLoadPackage {
  private final Handler handler = new Handler(Looper.getMainLooper());
  private WeakReference<Activity> current = new WeakReference<>(null);
  private WeakReference<Object> currentFacade = new WeakReference<>(null);
  private volatile SharedPreferences prefs;
  private volatile Context appContext;
  private volatile Object activeManager, originalExternal;
  private volatile Mp4ExternalEffect mp4Effect;
  private static final int PICK_MP4 = 48172;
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

    XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
      protected void afterHookedMethod(MethodHookParam m) {
        Context base = (Context) m.args[0];
        appContext = base.getApplicationContext();
        prefs = base.getSharedPreferences("modo_enfoque", Context.MODE_PRIVATE);
      }
    });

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

    // Banuba expone Background.blur(radius) en el efecto activo.
    try {
      XposedHelpers.findAndHookMethod("defpackage.cn3", p.classLoader, "e", new XC_MethodHook() {
        protected void afterHookedMethod(MethodHookParam m) {
          rememberFacade(m.thisObject);
        }
      });
      XposedHelpers.findAndHookMethod("defpackage.cn3", p.classLoader, "start", new XC_MethodHook() {
        protected void afterHookedMethod(MethodHookParam m) {
          rememberFacade(m.thisObject);
        }
      });
    } catch (Throwable t) {
      XposedBridge.log("Modo enfoque: no se pudo enganchar BanubaExternalEffectsFacade: " + t);
    }

    try {
      XposedHelpers.findAndHookMethod("defpackage.s54", p.classLoader, "a", new XC_MethodHook() {
        protected void afterHookedMethod(MethodHookParam m) { installMp4(m.thisObject, p.classLoader); }
      });
    } catch (Throwable t) { XposedBridge.log("Modo enfoque: hook del gestor de efectos: " + t); }

    XposedHelpers.findAndHookMethod(Activity.class, "onActivityResult", int.class, int.class, Intent.class, new XC_MethodHook() {
      protected void afterHookedMethod(MethodHookParam m) {
        if (((Integer)m.args[0]) != PICK_MP4 || ((Integer)m.args[1]) != Activity.RESULT_OK) return;
        Intent data=(Intent)m.args[2];
        if(data==null || data.getData()==null)return;
        Uri uri=data.getData();
        try { ((Activity)m.thisObject).getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch(Throwable ignored) {}
        prefs.edit().putString("mp4_uri",uri.toString()).putBoolean("mp4_enabled",true).apply();
        Object manager=activeManager;
        if(manager!=null) installMp4(manager,manager.getClass().getClassLoader());
        Toast.makeText((Activity)m.thisObject,"Vídeo seleccionado. Se aplicará al flujo de cámara si Tango mantiene activo el procesador.",Toast.LENGTH_LONG).show();
      }
    });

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

  private void rememberFacade(Object facade) {
    currentFacade = new WeakReference<>(facade);
    applyBlur(facade);
  }

  private void applyBlur(Object facade) {
    SharedPreferences sp = prefs;
    if (facade == null || sp == null || !sp.getBoolean("backgrounds", false)) return;
    try {
      Object banubaPlayer = XposedHelpers.getObjectField(facade, "r");
      if (banubaPlayer == null) return;
      Object engine = XposedHelpers.getObjectField(banubaPlayer, "b");
      if (engine == null) return;
      Object effect = XposedHelpers.getObjectField(engine, "c");
      if (effect == null) return;
      float radius = sp.getBoolean("blurEnabled", false)
          ? Math.max(0, Math.min(100, sp.getInt("blur", 50))) / 100.0f : 0.0f;
      String script = "Background = require('bnb_js/background'); Background.blur(" + radius + ");";
      XposedHelpers.callMethod(effect, "evalJs", script, null);
    } catch (Throwable t) {
      XposedBridge.log("Modo enfoque: error aplicando desenfoque Banuba: " + t);
    }
  }

  private void blurDialog(Activity a) {
    int currentValue = prefs.getInt("blur", 50);
    SeekBar seek = new SeekBar(a);
    seek.setMax(100);
    seek.setProgress(currentValue);
    new AlertDialog.Builder(a)
        .setTitle("Desenfoque de fondo")
        .setMessage("Intensidad: 0 = apagado, 100 = máximo.")
        .setView(seek)
        .setPositiveButton("Aplicar", (d, w) -> {
          prefs.edit().putBoolean("backgrounds", true)
              .putBoolean("blurEnabled", true)
              .putInt("blur", seek.getProgress()).apply();
          applyBlur(currentFacade.get());
          Toast.makeText(a, "Desenfoque guardado. Selecciona un fondo en Tango si aún no hay uno activo.", Toast.LENGTH_LONG).show();
        })
        .setNeutralButton("Desactivar", (d, w) -> {
          prefs.edit().putBoolean("blurEnabled", false).apply();
          applyBlur(currentFacade.get());
          Toast.makeText(a, "Desenfoque desactivado.", Toast.LENGTH_SHORT).show();
        })
        .setNegativeButton("Cancelar", null)
        .show();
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

  private void installMp4(Object manager, ClassLoader cl) {
    if(manager==null)return;
    try {
      Object q=XposedHelpers.getObjectField(manager,"q");
      Object controller=XposedHelpers.getObjectField(q,"c");
      Object original=XposedHelpers.getObjectField(q,"f");
      if(controller==null || original==null)return;
      boolean changed=activeManager!=manager || originalExternal!=original;
      if(changed) { activeManager=manager; originalExternal=original; }
      SharedPreferences sp=prefs;
      if(sp==null || !sp.getBoolean("mp4_enabled",false))return;
      String raw=sp.getString("mp4_uri",null);
      if(raw==null)return;
      boolean shouldApply=mp4Effect==null || changed;
      if(mp4Effect==null) mp4Effect=new Mp4ExternalEffect(appContext,Uri.parse(raw),cl);
      if(shouldApply) {
        Object accepted=XposedHelpers.callMethod(controller,"applyExternalEffect",mp4Effect.proxy());
        XposedBridge.log("Modo enfoque: solicitud de MP4 externo; resultado="+accepted);
      }
    } catch(Throwable t) { XposedBridge.log("Modo enfoque: fallo instalando MP4 externo: "+t); }
  }

  private void restoreCamera() {
    try {
      Object manager=activeManager;
      if(manager==null || originalExternal==null)return;
      Object q=XposedHelpers.getObjectField(manager,"q");
      Object controller=XposedHelpers.getObjectField(q,"c");
      XposedHelpers.callMethod(controller,"applyExternalEffect",originalExternal);
      mp4Effect=null; activeManager=null; originalExternal=null;
    } catch(Throwable t) { XposedBridge.log("Modo enfoque: fallo restaurando cámara: "+t); }
  }

  private void panel(Activity a) {
    int[] limits = {0, 30, 60, 120};
    String blurLabel = prefs.getBoolean("blurEnabled", false)
        ? prefs.getInt("blur", 50) + "%" : "apagado";
    String[] items = {
        "Límite diario: " + prefs.getInt("limit", 60) + " min (0 = sin límite)",
        "Confirmar compras: " + (prefs.getBoolean("confirm", true) ? "sí" : "no"),
        "Pedir 120 Hz: " + (prefs.getBoolean("hz", false) ? "sí" : "no"),
        "Efectos de fondo Tango: " + (prefs.getBoolean("backgrounds", false) ? "sí" : "no"),
        "Mejora de piel Banuba: " + (prefs.getBoolean("skin", false) ? "sí" : "no"),
        "Desenfoque de fondo: " + blurLabel,
        "Seleccionar vídeo MP4 para el directo",
        "Volver a cámara real"};
    new AlertDialog.Builder(a)
        .setTitle("Modo enfoque. Hoy: " + used() / 60000 + " min")
        .setItems(items, (d, which) -> {
          if (which == 5) { blurDialog(a); return; }
          if (which == 6) {
            Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("video/*");
            pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            a.startActivityForResult(pick,PICK_MP4);
            return;
          }
          if (which == 7) {
            restoreCamera();
            prefs.edit().putBoolean("mp4_enabled",false).apply();
            Toast.makeText(a,"Se solicitó restaurar la cámara original.",Toast.LENGTH_SHORT).show();
            panel(a);
            return;
          }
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
            Toast.makeText(a, "Cierra y vuelve a abrir Tango para aplicar los cambios.", Toast.LENGTH_LONG).show();
          }
          panel(a);
        })
        .setPositiveButton("Listo", null)
        .show();
  }
}
