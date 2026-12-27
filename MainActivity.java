package id.alamin.tv;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.res.Configuration;
import android.graphics.*;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.*;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import androidx.webkit.WebViewAssetLoader;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.Collections;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity {
  private static final int PORT = 8080;
  private static final int FIND_PORT = 8081;   // pencarian HP otomatis
  private static final int FRAME_MS = 50;      // 20 gambar per detik
  private final Object fresh = new Object();
  private final BlockingQueue<Bitmap> spare = new ArrayBlockingQueue<>(2);
  private final AtomicInteger busy = new AtomicInteger();
  private volatile DatagramSocket finder;
  private WifiManager.MulticastLock multicast;
  private String shownAddress = "";
  private final CopyOnWriteArrayList<Viewer> tvs = new CopyOnWriteArrayList<>();
  private volatile int browsers;
  private volatile boolean wantKey;
  private MediaCodec encoder;        // hanya dipakai di thread "frame"
  private Surface input;
  private byte[] config = new byte[0];
  private int encodedW, encodedH;

  private static class Viewer {
    final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(30);
    volatile boolean waiting = true;  // mulai dari gambar kunci
  }

  private static class Frame {
    final int w, h; final byte[] data;
    Frame(int w, int h, byte[] data) { this.w = w; this.h = h; this.data = data; }
  }
  private ValueCallback<Uri[]> picker;
  private WebView web;
  private WifiManager.WifiLock lock;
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
    WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
    // mode latensi rendah mematikan hemat daya Wi-Fi yang membuat siaran tersendat
    lock = wifi.createWifiLock(Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "siaran");
    lock.acquire();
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
    web = new WebView(this);
    setContentView(web);
    web.getSettings().setJavaScriptEnabled(true);
    web.getSettings().setDomStorageEnabled(true);
    web.getSettings().setMediaPlaybackRequiresUserGesture(false);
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
    multicast = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE)).createMulticastLock("cari");
    multicast.acquire();
    new Thread(this::answer).start();
    shownAddress = address();
    ui.postDelayed(this::watchAddress, 5000);
    ui.postDelayed(this::capture, 1000);
    new AlertDialog.Builder(this).setTitle("Alamat siaran")
        .setMessage("Di TV / Pi masukkan: " + address() + "\n\nAtau buka di browser: http://" + address() + ":" + PORT)
        .setPositiveButton("OK", null)
        .setNeutralButton("Ganti mode", (d, i) -> menu()).show();
  }

  // Salin area siaran di layar HP menjadi JPEG dengan irama tetap
  private void capture() {
    if (!alive) return;
    Rect r = area;
    if (viewers == 0 || r == null || r.width() < 2 || r.height() < 2) { ui.postDelayed(this::capture, 300); return; }
    // paling banyak dua gambar diproses bersamaan
    if (busy.get() >= 2) { ui.postDelayed(this::capture, 5); return; }
    // ukuran kelipatan 16 agar aman untuk encoder video
    int w = Math.max(16, Math.min(960, r.width()) & ~15), h = Math.max(16, (w * r.height() / r.width()) & ~15);
    Bitmap old = spare.poll();
    final Bitmap bmp = old != null && old.getWidth() == w && old.getHeight() == h
        ? old : Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    busy.incrementAndGet();
    try {
      PixelCopy.request(getWindow(), r, bmp, result -> {
        if (result == PixelCopy.SUCCESS) {
          if (!tvs.isEmpty()) encode(bmp);
          if (browsers > 0) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 17);
            bmp.compress(Bitmap.CompressFormat.JPEG, 60, out);
            synchronized (fresh) { frame = out.toByteArray(); fresh.notifyAll(); }
          }
        }
        spare.offer(bmp);
        busy.decrementAndGet();
      }, new Handler(worker.getLooper()));
      ui.postDelayed(this::capture, FRAME_MS);
    } catch (IllegalArgumentException e) {
      busy.decrementAndGet();
      ui.postDelayed(this::capture, 500);
    }
  }

  private void encode(Bitmap bmp) {
    try {
      if (encoder == null || encodedW != bmp.getWidth() || encodedH != bmp.getHeight()) {
        stopEncoder();
        encodedW = bmp.getWidth();
        encodedH = bmp.getHeight();
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", encodedW, encodedH);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 1000 / FRAME_MS);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        encoder = MediaCodec.createEncoderByType("video/avc");
        encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        input = encoder.createInputSurface();
        encoder.start();
      }
      if (wantKey) {
        wantKey = false;
        Bundle key = new Bundle();
        key.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        encoder.setParameters(key);
      }
      Canvas c = input.lockHardwareCanvas();
      c.drawBitmap(bmp, 0, 0, null);
      input.unlockCanvasAndPost(c);
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      int i = encoder.dequeueOutputBuffer(info, 10_000);
      while (i != MediaCodec.INFO_TRY_AGAIN_LATER) {
        if (i >= 0) {
          ByteBuffer b = encoder.getOutputBuffer(i);
          byte[] data = new byte[info.size];
          b.position(info.offset);
          b.get(data);
          if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) config = data;
          else publish(data, (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
          encoder.releaseOutputBuffer(i, false);
        }
        i = encoder.dequeueOutputBuffer(info, 0);
      }
    } catch (Exception e) {
      stopEncoder();
    }
  }

  private void publish(byte[] data, boolean key) {
    int head = key ? config.length : 0;
    ByteBuffer packet = ByteBuffer.allocate(12 + head + data.length);
    packet.putInt(encodedW).putInt(encodedH).putInt(head + data.length);
    if (key) packet.put(config);
    packet.put(data);
    for (Viewer v : tvs) {
      if (v.waiting && !key) continue;
      v.waiting = false;
      if (!v.queue.offer(packet.array())) { // TV tertinggal: ulang dari gambar kunci
        v.queue.clear();
        v.waiting = true;
        wantKey = true;
      }
    }
  }

  private void stopEncoder() {
    try { if (encoder != null) encoder.release(); } catch (Exception e) { /* sudah berhenti */ }
    if (input != null) input.release();
    encoder = null;
    input = null;
  }

  private void video(OutputStream out) throws IOException {
    Viewer v = new Viewer();
    synchronized (this) { viewers++; }
    tvs.add(v);
    wantKey = true;
    try {
      out.write("HTTP/1.1 200 OK\r\nContent-Type: video/h264\r\nConnection: close\r\n\r\n".getBytes());
      out.flush();
      while (alive) {
        byte[] packet = v.queue.poll(1, TimeUnit.SECONDS);
        out.write(packet != null ? packet : new byte[12]); // 12 nol = tanda masih hidup
        out.flush();
      }
    } catch (InterruptedException e) {
      // aplikasi ditutup
    } finally {
      tvs.remove(v);
      synchronized (this) { viewers--; }
    }
  }

  private void answer() {
    while (alive) {
      try (DatagramSocket s = new DatagramSocket(null)) {
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(FIND_PORT));
        finder = s;
        byte[] reply = "ADA ALAMIN".getBytes();
        while (alive) {
          DatagramPacket p = new DatagramPacket(new byte[32], 32);
          s.receive(p);
          if (new String(p.getData(), 0, p.getLength()).equals("CARI ALAMIN"))
            s.send(new DatagramPacket(reply, reply.length, p.getSocketAddress()));
        }
      } catch (IOException e) { SystemClock.sleep(1000); }
    }
  }

  private void watchAddress() {
    if (!alive) return;
    String now = address();
    if (!now.equals(shownAddress)) {
      shownAddress = now;
      Toast.makeText(this, "Alamat siaran: " + now, Toast.LENGTH_LONG).show();
    }
    ui.postDelayed(this::watchAddress, 5000);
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
      c.setTcpNoDelay(true);
      // batasi antrean kirim agar tunda tidak menumpuk saat Wi-Fi lambat
      c.setSendBufferSize(128 * 1024);
      OutputStream out = new BufferedOutputStream(c.getOutputStream(), 1 << 16);
      if (first.startsWith("GET /video")) video(out);
      else if (first.startsWith("GET /stream")) stream(out);
      else {
        String page = "<meta name=viewport content='width=device-width'><body style='margin:0;background:#000'>"
            + "<img src=/stream style='width:100vw;height:100vh;object-fit:contain'>"
            + "<script>let lost=0;setInterval(()=>fetch('/ping',{signal:AbortSignal.timeout(2500)})"
            + ".then(()=>{if(lost)location.reload()}).catch(()=>lost=1),3000)</script>";
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\n\r\n" + page).getBytes("UTF-8"));
        out.flush();
      }
    } catch (IOException e) { /* penonton terputus */ }
  }

  private void stream(OutputStream out) throws IOException {
    synchronized (this) { viewers++; browsers++; }
    try {
      out.write("HTTP/1.1 200 OK\r\nCache-Control: no-store\r\nContent-Type: multipart/x-mixed-replace; boundary=f\r\n\r\n".getBytes());
      byte[] last = null;
      long sent = 0;
      while (alive) {
        byte[] now;
        synchronized (fresh) {
          if (frame == last) {
            try { fresh.wait(1000); } catch (InterruptedException e) { return; }
          }
          now = frame;
        }
        // kirim ulang gambar diam tiap detik agar koneksi putus terdeteksi
        if (now != null && (now != last || System.currentTimeMillis() - sent > 1000)) {
          out.write(("--f\r\nContent-Type: image/jpeg\r\nContent-Length: " + now.length + "\r\n\r\n").getBytes());
          out.write(now);
          out.write("\r\n".getBytes());
          out.flush();
          last = now;
          sent = System.currentTimeMillis();
        }
      }
    } finally { synchronized (this) { viewers--; browsers--; } }
  }

  private String address() {
    String found = null;
    try {
      for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
        String name = n.getName();
        // lewati data seluler dan VPN, alamatnya tidak bisa dibuka dari TV
        if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("dummy")) continue;
        for (InetAddress a : Collections.list(n.getInetAddresses()))
          if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
            if (name.contains("wlan") || name.startsWith("ap")) return a.getHostAddress();
            found = a.getHostAddress();
          }
      }
    } catch (SocketException e) { /* tidak ada jaringan */ }
    return found != null ? found : "(Wi-Fi belum tersambung)";
  }

  // ---------- TV / PID: hanya menampilkan, tanpa WebView supaya ringan ----------
  private SurfaceView view;
  private FrameLayout box;
  private TextView status;

  private void screen() {
    box = new FrameLayout(this);
    box.setBackgroundColor(Color.BLACK);
    view = new SurfaceView(this);
    status = new TextView(this);
    status.setTextColor(Color.WHITE);
    status.setTextSize(20);
    status.setGravity(Gravity.CENTER);
    box.addView(view);
    box.addView(status);
    box.setOnClickListener(x -> ask());
    setContentView(box);
    String ip = pref.getString("ip", "");
    new Thread(() -> watch(ip)).start();
  }

  private void say(String text) {
    ui.post(() -> { if (alive) status.setText(text); });
  }

  // Terima gambar terus-menerus. Bila putus, cari HP lagi walau IP-nya berubah
  private void watch(String ip) {
    while (alive) {
      if (!ip.isEmpty() && view.getHolder().getSurface().isValid()) receive(ip);
      if (!alive) break;
      say("Mencari HP ...\nTekan OK atau Back untuk isi alamat manual");
      String found = discover();
      if (found != null) {
        ip = found;
        pref.edit().putString("ip", found).apply();
      }
      SystemClock.sleep(500);
    }
  }

  private void receive(String ip) {
    HttpURLConnection link = null;
    Thread player = null;
    BlockingQueue<Frame> queue = new ArrayBlockingQueue<>(40);
    try {
      say("Menyambungkan ke " + ip + " ...");
      link = (HttpURLConnection) new URL("http://" + ip + ":" + PORT + "/video").openConnection();
      link.setConnectTimeout(3000);
      link.setReadTimeout(6000);
      DataInputStream in = new DataInputStream(new BufferedInputStream(link.getInputStream(), 1 << 16));
      say("Tersambung, menunggu gambar dari HP");
      player = new Thread(() -> play(queue));
      player.start();
      while (alive && player.isAlive()) {
        int w = in.readInt(), h = in.readInt(), length = in.readInt();
        if (length == 0) continue;
        if (length < 0 || length > 4_000_000) throw new IOException("data rusak");
        byte[] data = new byte[length];
        in.readFully(data);
        // video tidak boleh dibuang di tengah, jadi tunggu sampai ada tempat
        Frame f = new Frame(w, h, data);
        while (alive && player.isAlive() && !queue.offer(f, 200, TimeUnit.MILLISECONDS)) { }
      }
    } catch (Exception | OutOfMemoryError e) {
      SystemClock.sleep(500);
    } finally {
      if (player != null) {
        player.interrupt();
        try { player.join(2000); } catch (InterruptedException e) { /* lanjut */ }
      }
      if (link != null) link.disconnect();
    }
  }

  // Putar dengan jarak waktu rata, cadangan 0,2 detik untuk menutupi Wi-Fi yang tersendat
  private void play(BlockingQueue<Frame> queue) {
    MediaCodec decoder = null;
    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    int w = 0, h = 0;
    long due = 0, count = 0;
    try {
      while (alive) {
        Frame f = queue.take();
        if (decoder == null) {
          w = f.w;
          h = f.h;
          fit(w, h);
          MediaFormat format = MediaFormat.createVideoFormat("video/avc", w, h);
          format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 20);
          decoder = MediaCodec.createDecoderByType("video/avc");
          decoder.configure(format, view.getHolder().getSurface(), null, 0);
          decoder.start();
          say("");
        } else if (f.w != w || f.h != h) return; // ukuran berubah: sambung ulang

        long now = SystemClock.uptimeMillis();
        if (now - due > 300) due = now + 200;
        else if (due < now) due = now;
        SystemClock.sleep(Math.max(0, due - now));
        due += queue.size() > 6 ? FRAME_MS - 8 : FRAME_MS;

        int i = decoder.dequeueInputBuffer(500_000);
        if (i < 0) return;
        ByteBuffer b = decoder.getInputBuffer(i);
        b.clear();
        b.put(f.data);
        decoder.queueInputBuffer(i, 0, f.data.length, count++ * FRAME_MS * 1000, 0);
        int o = decoder.dequeueOutputBuffer(info, 10_000);
        while (o != MediaCodec.INFO_TRY_AGAIN_LATER) {
          if (o >= 0) decoder.releaseOutputBuffer(o, true);
          o = decoder.dequeueOutputBuffer(info, 0);
        }
      }
    } catch (Exception | OutOfMemoryError e) {
      // sambung ulang dari receive()
    } finally {
      if (decoder != null) decoder.release();
    }
  }

  // Jaga perbandingan gambar agar tidak gepeng
  private void fit(int w, int h) {
    ui.post(() -> {
      float scale = Math.min((float) box.getWidth() / w, (float) box.getHeight() / h);
      view.setLayoutParams(new FrameLayout.LayoutParams((int) (w * scale), (int) (h * scale), Gravity.CENTER));
    });
  }

  // Tanya seluruh jaringan Wi-Fi: di mana HP-nya?
  private String discover() {
    try (DatagramSocket s = new DatagramSocket()) {
      s.setBroadcast(true);
      s.setSoTimeout(1500);
      byte[] ask = "CARI ALAMIN".getBytes();
      for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
        for (InterfaceAddress a : n.getInterfaceAddresses()) {
          if (a.getBroadcast() == null) continue;
          try { s.send(new DatagramPacket(ask, ask.length, a.getBroadcast(), FIND_PORT)); }
          catch (IOException e) { /* coba jaringan lain */ }
        }
      DatagramPacket p = new DatagramPacket(new byte[32], 32);
      s.receive(p);
      if (new String(p.getData(), 0, p.getLength()).equals("ADA ALAMIN")) return p.getAddress().getHostAddress();
    } catch (IOException e) { /* belum ditemukan */ }
    return null;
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
    if (finder != null) finder.close();
    if (multicast != null && multicast.isHeld()) multicast.release();
    if (worker != null) {
      new Handler(worker.getLooper()).post(this::stopEncoder);
      worker.quitSafely();
    }
    if (web != null) web.destroy();
    if (lock != null && lock.isHeld()) lock.release();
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
