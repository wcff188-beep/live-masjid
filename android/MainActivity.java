package id.alamin.tv;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.res.Configuration;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import androidx.webkit.WebViewAssetLoader;
import java.io.*;
import java.net.*;
import java.util.Collections;

public class MainActivity extends Activity {
  private static final int PORT = 8080;
  private ValueCallback<Uri[]> picker;
  private WebView web;
  private SharedPreferences pref;
  private ServerSocket server;
  private HandlerThread worker;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private volatile Rect area;
  private volatile byte[] frame;
  private volatile int viewers;
  private volatile boolean alive = true;

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    pref = getSharedPreferences("mode", 0);
    web = new WebView(this);
    setContentView(web);
    web.getSettings().setJavaScriptEnabled(true);
    web.getSettings().setDomStorageEnabled(true);
    web.getSettings().setMediaPlaybackRequiresUserGesture(false);
    String mode = pref.getString("mode", "");
    if (mode.equals("kamera")) camera();
    else if (mode.equals("layar")) screen();
    else menu();
  }

  private void menu() {
    int type = getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK;
    String[] items = {"Kamera dan server (HP)", "Layar penerima (TV / Pi)"};
    if (type == Configuration.UI_MODE_TYPE_TELEVISION) items = new String[]{"Layar penerima (TV / Pi)"};
    final String[] list = items;
    new AlertDialog.Builder(this).setTitle("Perangkat ini dipakai sebagai")
        .setItems(list, (d, i) -> {
          pref.edit().putString("mode", list[i].startsWith("Kamera") ? "kamera" : "layar").apply();
          recreate();
        }).show();
  }

  // ---------- HP: kamera, overlay, dan server ----------
  private void camera() {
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
    web.addJavascriptInterface(new Object() {
      @JavascriptInterface public void rect(float x, float y, float w, float h) {
        area = new Rect((int) x, (int) y, (int) (x + w), (int) (y + h));
      }
    }, "Siaran");
    requestPermissions(new String[]{Manifest.permission.CAMERA}, 2);
    web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
    worker = new HandlerThread("frame");
    worker.start();
    new Thread(this::serve).start();
    ui.postDelayed(this::capture, 1000);
    new AlertDialog.Builder(this).setTitle("Alamat siaran")
        .setMessage("Di TV / Pi masukkan: " + address() + "\n\nAtau buka di browser: http://" + address() + ":" + PORT)
        .setPositiveButton("OK", null)
        .setNeutralButton("Ganti mode", (d, i) -> menu()).show();
  }

  // Salin area siaran di layar HP menjadi JPEG (sekitar 12 gambar per detik)
  private void capture() {
    if (!alive) return;
    Rect r = area;
    if (viewers == 0 || r == null || r.width() < 2 || r.height() < 2) { ui.postDelayed(this::capture, 300); return; }
    int w = Math.min(1280, r.width()), h = Math.max(1, w * r.height() / r.width());
    Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    try {
      PixelCopy.request(getWindow(), r, bmp, result -> {
        if (result == PixelCopy.SUCCESS) {
          ByteArrayOutputStream out = new ByteArrayOutputStream();
          bmp.compress(Bitmap.CompressFormat.JPEG, 70, out);
          frame = out.toByteArray();
        }
        bmp.recycle();
        ui.postDelayed(this::capture, 60);
      }, new Handler(worker.getLooper()));
    } catch (IllegalArgumentException e) { ui.postDelayed(this::capture, 500); }
  }

  private void serve() {
    try {
      server = new ServerSocket();
      server.setReuseAddress(true);
      server.bind(new InetSocketAddress(PORT));
      while (alive) {
        Socket s = server.accept();
        new Thread(() -> client(s)).start();
      }
    } catch (IOException e) {
      if (alive) ui.post(() -> Toast.makeText(this, "Server gagal dibuka", Toast.LENGTH_LONG).show());
    }
  }

  private void client(Socket s) {
    try (Socket c = s) {
      BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream()));
      String first = in.readLine();
      String line = first;
      while (line != null && !line.isEmpty()) line = in.readLine();
      if (first == null) return;
      OutputStream out = c.getOutputStream();
      if (first.startsWith("GET /stream")) stream(out);
      else {
        String page = "<meta name=viewport content='width=device-width'><body style='margin:0;background:#000'>"
            + "<img src=/stream style='width:100vw;height:100vh;object-fit:contain'>"
            + "<script>let lost=0;setInterval(()=>fetch('/ping',{signal:AbortSignal.timeout(2500)})"
            + ".then(()=>{if(lost)location.reload()}).catch(()=>lost=1),3000)</script>";
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\n\r\n" + page).getBytes("UTF-8"));
      }
    } catch (IOException e) { /* penonton terputus */ }
  }

  private void stream(OutputStream out) throws IOException {
    synchronized (this) { viewers++; }
    try {
      out.write("HTTP/1.1 200 OK\r\nCache-Control: no-store\r\nContent-Type: multipart/x-mixed-replace; boundary=f\r\n\r\n".getBytes());
      byte[] last = null;
      long sent = 0;
      while (alive) {
        byte[] now = frame;
        // kirim ulang gambar diam tiap detik agar koneksi putus terdeteksi
        if (now != null && (now != last || System.currentTimeMillis() - sent > 1000)) {
          out.write(("--f\r\nContent-Type: image/jpeg\r\nContent-Length: " + now.length + "\r\n\r\n").getBytes());
          out.write(now);
          out.write("\r\n".getBytes());
          out.flush();
          last = now;
          sent = System.currentTimeMillis();
        }
        SystemClock.sleep(20);
      }
    } finally { synchronized (this) { viewers--; } }
  }

  private String address() {
    String found = null;
    try {
      for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
        for (InetAddress a : Collections.list(n.getInetAddresses()))
          if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
            if (n.getName().startsWith("wlan") || n.getName().startsWith("ap")) return a.getHostAddress();
            found = a.getHostAddress();
          }
    } catch (SocketException e) { /* tidak ada jaringan */ }
    return found != null ? found : "(Wi-Fi belum tersambung)";
  }

  // ---------- TV / Pi: hanya menampilkan ----------
  private void screen() {
    web.setWebViewClient(new WebViewClient() {
      @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
        if (r.isForMainFrame()) {
          Toast.makeText(MainActivity.this, "Mencari HP... tekan Back untuk ganti alamat", Toast.LENGTH_SHORT).show();
          ui.postDelayed(() -> { if (alive) v.loadUrl(r.getUrl().toString()); }, 3000);
        }
      }
    });
    String ip = pref.getString("ip", "");
    if (ip.isEmpty()) ask(); else web.loadUrl("http://" + ip + ":" + PORT + "/");
  }

  private void ask() {
    EditText field = new EditText(this);
    field.setSingleLine();
    field.setHint("contoh: 192.168.1.10");
    field.setText(pref.getString("ip", ""));
    new AlertDialog.Builder(this).setTitle("Alamat IP HP").setView(field)
        .setPositiveButton("Sambungkan", (d, i) -> {
          pref.edit().putString("ip", field.getText().toString().trim()).apply();
          recreate();
        })
        .setNeutralButton("Ganti mode", (d, i) -> menu()).show();
  }

  @Override public void onBackPressed() {
    if (pref.getString("mode", "").equals("layar")) ask();
    else new AlertDialog.Builder(this).setTitle("Alamat siaran: " + address())
        .setPositiveButton("Keluar", (d, i) -> finish())
        .setNeutralButton("Ganti mode", (d, i) -> menu())
        .setNegativeButton("Batal", null).show();
  }

  @Override protected void onDestroy() {
    alive = false;
    ui.removeCallbacksAndMessages(null);
    try { if (server != null) server.close(); } catch (IOException e) { /* sudah tertutup */ }
    if (worker != null) worker.quitSafely();
    web.destroy();
    super.onDestroy();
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
