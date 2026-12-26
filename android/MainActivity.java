package id.alamin.tv;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import androidx.webkit.WebViewAssetLoader;
import com.pedro.common.ConnectChecker;
import com.pedro.encoder.input.gl.render.filters.object.ImageObjectFilterRender;
import com.pedro.encoder.input.sources.video.Camera2Source;
import com.pedro.library.generic.GenericStream;

public class MainActivity extends Activity implements ConnectChecker {
  private ValueCallback<Uri[]> picker;
  private WebView web;
  private FrameLayout root, box;
  private SurfaceView preview;
  private Button stopBtn;
  private LinearLayout controls;
  private GenericStream stream;
  private ImageObjectFilterRender filter;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private boolean live;

  // Gambar overlay web (logo, judul, running text) ke video siaran, 10x per detik
  private final Runnable overlay = new Runnable() {
    @Override public void run() {
      if (filter == null || web.getWidth() == 0) return;
      Bitmap b = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888);
      Canvas c = new Canvas(b);
      c.scale(1280f / web.getWidth(), 720f / web.getHeight());
      web.draw(c);
      filter.setImage(b);
      ui.postDelayed(this, 100);
    }
  };

  @Override protected void onCreate(Bundle state) {
    super.onCreate(state);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    root = new FrameLayout(this);
    box = new FrameLayout(this);
    preview = new SurfaceView(this);
    preview.setVisibility(View.GONE);
    web = new WebView(this);
    box.addView(preview, new FrameLayout.LayoutParams(-1, -1));
    box.addView(web, new FrameLayout.LayoutParams(-1, -1));
    root.addView(box, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
    // Tombol asli Android: tidak ikut tersiar
    stopBtn = new Button(this);
    stopBtn.setText("■ Stop");
    stopBtn.setAlpha(0.7f);
    stopBtn.setOnClickListener(v -> askStop());
    controls = new LinearLayout(this);
    controls.setVisibility(View.GONE);
    controls.addView(stopBtn);
    controls.addView(zoomButton("−", "setZoom(zoom-.25)"));
    controls.addView(zoomButton("+", "setZoom(zoom+.25)"));
    root.addView(controls, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT));
    setContentView(root);

    web.getSettings().setJavaScriptEnabled(true);
    web.getSettings().setDomStorageEnabled(true);
    web.getSettings().setMediaPlaybackRequiresUserGesture(false);
    web.addJavascriptInterface(new Object() {
      @JavascriptInterface public void mirror() {
        try { startActivity(new Intent("android.settings.CAST_SETTINGS")); }
        catch (android.content.ActivityNotFoundException e) {
          startActivity(new Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS));
        }
      }
      @JavascriptInterface public void zoom(float level) {
        ui.post(() -> cameraZoom(level));
      }
      @JavascriptInterface public void live(String key, String facing, boolean light) {
        ui.post(() -> startLive(key, facing, light));
      }
    }, "Android");
    final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
        .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this)).build();
    web.setWebViewClient(new WebViewClient() {
      @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
        return loader.shouldInterceptRequest(r.getUrl());
      }
    });
    web.setWebChromeClient(new WebChromeClient() {
      @Override public void onPermissionRequest(PermissionRequest r) {
        r.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
      }
      @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
        if (picker != null) picker.onReceiveValue(null);
        picker = cb;
        Intent i = new Intent(Intent.ACTION_GET_CONTENT).setType("*/*")
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "application/pdf"});
        startActivityForResult(i, 1);
        return true;
      }
    });
    requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 2);
    web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
  }

  private Button zoomButton(String text, String js) {
    Button b = new Button(this);
    b.setText(text);
    b.setAlpha(0.7f);
    b.setOnClickListener(v -> web.evaluateJavascript(js, null));
    return b;
  }

  private void cameraZoom(float level) {
    if (stream != null) ((Camera2Source) stream.getVideoSource()).setZoom(level);
  }

  private void startLive(String key, String facing, boolean light) {
    if (live) return;
    if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 2);
      toast("Izinkan kamera dan mikrofon, lalu coba lagi");
      return;
    }
    live = true;
    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
    web.evaluateJavascript("liveMode(true)", null);
    web.setBackgroundColor(Color.TRANSPARENT);
    web.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
    preview.setVisibility(View.VISIBLE);
    controls.setVisibility(View.VISIBLE);
    // Tunggu layar berputar dan kamera web dilepas
    ui.postDelayed(() -> {
      int w = root.getWidth(), h = root.getHeight();
      int bw = Math.min(w, h * 16 / 9);
      box.setLayoutParams(new FrameLayout.LayoutParams(bw, bw * 9 / 16, Gravity.CENTER));
    }, 700);
    ui.postDelayed(() -> {
      if (!live) return;
      try {
        stream = new GenericStream(this, this);
        if (!stream.prepareVideo(light ? 854 : 1280, light ? 480 : 720, light ? 1200000 : 2500000, 30, 2, 0)
            || !stream.prepareAudio(44100, true, 128000)) throw new IllegalStateException("encoder tidak didukung");
        stream.startPreview(preview.getHolder().getSurface(), preview.getWidth(), preview.getHeight());
        if (facing.equals("user")) ((Camera2Source) stream.getVideoSource()).switchCamera();
        filter = new ImageObjectFilterRender();
        stream.getGlInterface().addFilter(filter);
        filter.setScale(100f, 100f);
        filter.setPosition(0f, 0f);
        ui.post(overlay);
        stream.startStream("rtmps://a.rtmps.youtube.com/live2/" + key);
        web.evaluateJavascript("setZoom(zoom)", null);
        toast("Menghubungkan ke YouTube...");
      } catch (Exception e) {
        stopLive();
        toast("Live gagal: " + e.getMessage());
      }
    }, 1500);
  }

  private void stopLive() {
    if (!live) return;
    live = false;
    ui.removeCallbacksAndMessages(null);
    filter = null;
    if (stream != null) {
      if (stream.isStreaming()) stream.stopStream();
      if (stream.isOnPreview()) stream.stopPreview();
      stream.release();
      stream = null;
    }
    preview.setVisibility(View.GONE);
    controls.setVisibility(View.GONE);
    box.setLayoutParams(new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
    web.setLayerType(View.LAYER_TYPE_NONE, null);
    web.setBackgroundColor(Color.BLACK);
    setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    web.evaluateJavascript("liveMode(false)", null);
  }

  private void askStop() {
    new AlertDialog.Builder(this).setMessage("Akhiri siaran langsung?")
        .setPositiveButton("Akhiri", (d, i) -> stopLive())
        .setNegativeButton("Batal", null).show();
  }

  private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

  @Override public void onConnectionStarted(String url) {}
  @Override public void onConnectionSuccess() { runOnUiThread(() -> toast("Terhubung. Cek YouTube Studio")); }
  @Override public void onConnectionFailed(String reason) {
    runOnUiThread(() -> { stopLive(); toast("Sambungan gagal: " + reason); });
  }
  @Override public void onDisconnect() {}
  @Override public void onAuthError() { runOnUiThread(() -> { stopLive(); toast("Stream key ditolak"); }); }
  @Override public void onAuthSuccess() {}

  @Override public void onBackPressed() {
    if (live) askStop(); else super.onBackPressed();
  }

  @Override protected void onStop() {
    stopLive();
    super.onStop();
  }

  @Override public void onWindowFocusChanged(boolean focus) {
    super.onWindowFocusChanged(focus);
    if (!focus) return;
    if (Build.VERSION.SDK_INT >= 28) {
      WindowManager.LayoutParams lp = getWindow().getAttributes();
      lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
      getWindow().setAttributes(lp);
    }
    getWindow().getDecorView().setSystemUiVisibility(5894);
  }

  @Override protected void onActivityResult(int code, int result, Intent data) {
    if (code == 1 && picker != null) {
      picker.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
      picker = null;
    }
  }
}
