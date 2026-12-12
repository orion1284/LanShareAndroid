package com.local.lanshare;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int UDP_PORT = 45678;
    private static final int HTTP_PORT = 8080;
    private static final String MAGIC_HEADER = "LANSHARE_V1";

    private final String selfId = Build.MODEL + "-" + (System.currentTimeMillis() % 10000);
    private final String devName = (Build.MANUFACTURER + " " + Build.MODEL).replace("|", "-");

    private final ConcurrentHashMap<String, Peer> peers = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private volatile boolean running = true;

    private WifiManager.MulticastLock multicastLock;
    private ServerSocket serverSocket;

    private TextView statusText;
    private TextView netDiagText;
    private TextView fileInfoText;
    private LinearLayout peersContainer;
    private final List<Uri> pendingUris = new ArrayList<>();

    static class Peer {
        final String id;
        final String name;
        final String ip;
        final int port;
        final long lastSeen;

        Peer(String id, String name, String ip, int port, long lastSeen) {
            this.id = id;
            this.name = name;
            this.ip = ip;
            this.port = port;
            this.lastSeen = lastSeen;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        requestStoragePermissionsIfNeeded();
        acquireMulticastLock();
        buildUI();
        handleIncomingIntent(getIntent());

        startHttpServer();
        startUdpBroadcaster();
        startUdpListener();
        startPeerCleanup();
    }

    private void requestStoragePermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                        android.Manifest.permission.READ_EXTERNAL_STORAGE
                }, 201);
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null) {
            handleIncomingIntent(intent);
        }
    }

    private void acquireMulticastLock() {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("lanshare_lock");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private String getLocalIpAddress() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!addr.isLoopbackAddress() && addr.getHostAddress() != null && !addr.getHostAddress().contains(":")) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "нет IP";
    }

    private void setDiag(String msg) {
        runOnUiThread(() -> {
            if (netDiagText != null) {
                netDiagText.setText(msg);
            }
        });
    }

    private void buildUI() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#121212"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(40, 40, 40, 40);

        TextView title = new TextView(this);
        title.setText("LanShare (" + devName + ")");
        title.setTextSize(20f);
        title.setTextColor(Color.WHITE);
        root.addView(title);

        netDiagText = new TextView(this);
        netDiagText.setText("IP: " + getLocalIpAddress() + ":" + HTTP_PORT + " | UDP:" + UDP_PORT);
        netDiagText.setTextColor(Color.parseColor("#90CAF9"));
        netDiagText.setTextSize(13f);
        netDiagText.setPadding(0, 8, 0, 12);
        root.addView(netDiagText);

        fileInfoText = new TextView(this);
        fileInfoText.setText("Файл не выбран. Нажмите «Поделиться» в другом приложении или выберите файл ниже.");
        fileInfoText.setTextColor(Color.parseColor("#BBBBBB"));
        fileInfoText.setPadding(0, 12, 0, 20);
        root.addView(fileInfoText);

        Button pickBtn = new Button(this);
        pickBtn.setText("Выбрать файл");
        pickBtn.setOnClickListener(v -> {
            Intent pickIntent = new Intent(Intent.ACTION_GET_CONTENT);
            pickIntent.setType("*/*");
            pickIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(pickIntent, "Выберите файл"), 101);
        });
        root.addView(pickBtn);

        TextView peersHeader = new TextView(this);
        peersHeader.setText("Устройства в сети:");
        peersHeader.setTextSize(16f);
        peersHeader.setTextColor(Color.WHITE);
        peersHeader.setPadding(0, 32, 0, 12);
        root.addView(peersHeader);

        peersContainer = new LinearLayout(this);
        peersContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(peersContainer);

        statusText = new TextView(this);
        statusText.setText("Ожидание...");
        statusText.setTextColor(Color.parseColor("#4CAF50"));
        statusText.setPadding(0, 24, 0, 0);
        root.addView(statusText);

        scroll.addView(root);
        setContentView(scroll);
        refreshPeersUI();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 101 && resultCode == RESULT_OK && data != null) {
            pendingUris.clear();
            if (data.getClipData() != null) {
                int count = data.getClipData().getItemCount();
                for (int i = 0; i < count; i++) {
                    pendingUris.add(data.getClipData().getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                pendingUris.add(data.getData());
            }
            updateFileInfoLabel();
        }
    }

    @SuppressWarnings("deprecation")
    private void handleIncomingIntent(Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) {
                pendingUris.clear();
                pendingUris.add(uri);
                updateFileInfoLabel();
            }
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null && !list.isEmpty()) {
                pendingUris.clear();
                pendingUris.addAll(list);
                updateFileInfoLabel();
            }
        }
    }

    private void updateFileInfoLabel() {
        if (pendingUris.isEmpty()) {
            fileInfoText.setText("Файл не выбран.");
        } else if (pendingUris.size() == 1) {
            fileInfoText.setText("Готово к отправке: " + getFileName(pendingUris.get(0)));
        } else {
            fileInfoText.setText("Готово к отправке файлов: " + pendingUris.size());
        }
    }

    private String getFileName(Uri uri) {
        String name = "file_" + System.currentTimeMillis();
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = cursor.getString(idx);
                    if (n != null && !n.trim().isEmpty()) {
                        name = n;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return name;
    }

    private void refreshPeersUI() {
        runOnUiThread(() -> {
            peersContainer.removeAllViews();
            if (peers.isEmpty()) {
                TextView empty = new TextView(this);
                empty.setText("Поиск устройств в Wi-Fi...");
                empty.setTextColor(Color.parseColor("#888888"));
                peersContainer.addView(empty);
                return;
            }

            List<Peer> list = new ArrayList<>(peers.values());
            Collections.sort(list, Comparator.comparing(p -> p.name));

            for (Peer peer : list) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackgroundColor(Color.parseColor("#1E1E1E"));
                row.setPadding(24, 20, 24, 20);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                lp.setMargins(0, 0, 0, 16);
                row.setLayoutParams(lp);

                LinearLayout info = new LinearLayout(this);
                info.setOrientation(LinearLayout.VERTICAL);
                info.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView nameView = new TextView(this);
                nameView.setText(peer.name);
                nameView.setTextSize(16f);
                nameView.setTextColor(Color.WHITE);
                info.addView(nameView);

                TextView ipView = new TextView(this);
                ipView.setText(peer.ip + ":" + peer.port);
                ipView.setTextSize(12f);
                ipView.setTextColor(Color.parseColor("#AAAAAA"));
                info.addView(ipView);

                Button sendBtn = new Button(this);
                sendBtn.setText("Отправить");
                sendBtn.setOnClickListener(v -> sendFilesToPeer(peer));

                row.addView(info);
                row.addView(sendBtn);
                peersContainer.addView(row);
            }
        });
    }

    private void sendFilesToPeer(Peer peer) {
        if (pendingUris.isEmpty()) {
            Toast.makeText(this, "Сначала выберите файл", Toast.LENGTH_SHORT).show();
            return;
        }
        final List<Uri> toSend = new ArrayList<>(pendingUris);
        executor.execute(() -> {
            runOnUiThread(() -> {
                statusText.setTextColor(Color.parseColor("#FFA726"));
                statusText.setText("Отправка на " + peer.name + "...");
            });
            try {
                for (Uri uri : toSend) {
                    String fileName = getFileName(uri);
                    String encodedName = URLEncoder.encode(fileName, "UTF-8");
                    URL url = new URL("http://" + peer.ip + ":" + peer.port + "/api/upload");
                    HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setConnectTimeout(5000);
                    conn.setReadTimeout(15000);
                    conn.setRequestProperty("X-File-Name", encodedName);
                    conn.setChunkedStreamingMode(64 * 1024);

                    try (InputStream in = getContentResolver().openInputStream(uri);
                         OutputStream out = conn.getOutputStream()) {
                        if (in != null) {
                            copyStream(in, out);
                        }
                    }
                    int code = conn.getResponseCode();
                    conn.disconnect();
                    if (code < 200 || code >= 300) {
                        throw new IOException("HTTP код " + code);
                    }
                }
                runOnUiThread(() -> {
                    statusText.setTextColor(Color.parseColor("#4CAF50"));
                    statusText.setText("Успешно отправлено на " + peer.name + "!");
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    statusText.setTextColor(Color.parseColor("#EF5350"));
                    statusText.setText("Ошибка: " + e.getMessage());
                });
            }
        });
    }

    private List<InetAddress> getBroadcastAddresses() {
        List<InetAddress> targets = new ArrayList<>();
        try {
            targets.add(InetAddress.getByName("255.255.255.255"));
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                    InetAddress bcast = ia.getBroadcast();
                    if (bcast != null && !targets.contains(bcast)) {
                        targets.add(bcast);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return targets;
    }

    private void startUdpBroadcaster() {
        executor.execute(() -> {
            try (DatagramSocket socket = new DatagramSocket()) {
                socket.setBroadcast(true);
                byte[] msg = (MAGIC_HEADER + "|" + selfId + "|" + devName + "|" + HTTP_PORT)
                        .getBytes(StandardCharsets.UTF_8);
                while (running) {
                    for (InetAddress target : getBroadcastAddresses()) {
                        try {
                            socket.send(new DatagramPacket(msg, msg.length, target, UDP_PORT));
                        } catch (Exception ignored) {
                        }
                    }
                    Thread.sleep(2000);
                }
            } catch (Exception e) {
                setDiag("IP: " + getLocalIpAddress() + " | UDP send err: " + e.getMessage());
            }
        });
    }

    private void startUdpListener() {
        executor.execute(() -> {
            try (DatagramSocket socket = new DatagramSocket(null)) {
                socket.setReuseAddress(true);
                socket.setBroadcast(true);
                socket.bind(new InetSocketAddress(UDP_PORT));
                setDiag("IP: " + getLocalIpAddress() + ":" + HTTP_PORT + " | UDP слушает " + UDP_PORT);

                byte[] buf = new byte[1024];
                while (running) {
                    try {
                        DatagramPacket packet = new DatagramPacket(buf, buf.length);
                        socket.receive(packet);
                        String text = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                        String[] parts = text.split("\\|");
                        if (parts.length == 4 && MAGIC_HEADER.equals(parts[0])) {
                            String id = parts[1];
                            String name = parts[2];
                            int port = HTTP_PORT;
                            try {
                                port = Integer.parseInt(parts[3]);
                            } catch (NumberFormatException ignored) {
                            }
                            if (!id.equals(selfId) && packet.getAddress() != null) {
                                String ip = packet.getAddress().getHostAddress();
                                peers.put(id, new Peer(id, name, ip, port, System.currentTimeMillis()));
                                refreshPeersUI();
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception e) {
                setDiag("IP: " + getLocalIpAddress() + " | UDP bind err: " + e.getMessage());
            }
        });
    }

    private void startPeerCleanup() {
        executor.execute(() -> {
            while (running) {
                try {
                    Thread.sleep(3000);
                    long now = System.currentTimeMillis();
                    int before = peers.size();
                    peers.entrySet().removeIf(entry -> now - entry.getValue().lastSeen > 8000);
                    if (peers.size() != before) {
                        refreshPeersUI();
                    }
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        });
    }

    private void startHttpServer() {
        executor.execute(() -> {
            try {
                serverSocket = new ServerSocket(HTTP_PORT);
                while (running) {
                    Socket client = serverSocket.accept();
                    executor.execute(() -> handleClient(client));
                }
            } catch (Exception e) {
                setDiag("IP: " + getLocalIpAddress() + " | HTTP err: " + e.getMessage());
            }
        });
    }

    private void handleClient(Socket client) {
        try (Socket sock = client) {
            sock.setSoTimeout(30000);
            BufferedInputStream input = new BufferedInputStream(sock.getInputStream());
            String firstLine = readLineAscii(input);
            if (firstLine == null || !firstLine.startsWith("POST /api/upload")) {
                sendHttpResponse(sock.getOutputStream(), 404, "Not Found");
                return;
            }

            String rawFileName = "received_" + System.currentTimeMillis();
            long contentLength = -1;
            boolean chunked = false;

            while (true) {
                String line = readLineAscii(input);
                if (line == null || line.isEmpty()) break;
                String lower = line.toLowerCase();
                if (lower.startsWith("x-file-name:")) {
                    rawFileName = line.substring(line.indexOf(':') + 1).trim();
                } else if (lower.startsWith("content-length:")) {
                    try {
                        contentLength = Long.parseLong(line.substring(line.indexOf(':') + 1).trim());
                    } catch (NumberFormatException ignored) {
                    }
                } else if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) {
                    chunked = true;
                }
            }

            String decodedName = rawFileName;
            try {
                decodedName = URLDecoder.decode(rawFileName, "UTF-8");
            } catch (Exception ignored) {
            }
            int slash = Math.max(decodedName.lastIndexOf('/'), decodedName.lastIndexOf('\\'));
            if (slash >= 0) {
                decodedName = decodedName.substring(slash + 1);
            }
            if (decodedName.trim().isEmpty()) {
                decodedName = "received_" + System.currentTimeMillis();
            }

            final String incomingName = decodedName;
            runOnUiThread(() -> {
                statusText.setTextColor(Color.parseColor("#FFA726"));
                statusText.setText("Приём файла: " + incomingName + "...");
            });

            File saved = saveIncomingFile(incomingName, input, contentLength, chunked);
            sendHttpResponse(sock.getOutputStream(), 200, "OK");

            final String savedPath = saved.getAbsolutePath();
            runOnUiThread(() -> {
                statusText.setTextColor(Color.parseColor("#4CAF50"));
                statusText.setText("Получен файл: " + savedPath);
            });
        } catch (Exception e) {
            final String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            try {
                sendHttpResponse(client.getOutputStream(), 500, "Error: " + errMsg);
            } catch (Exception ignored) {
            }
            runOnUiThread(() -> {
                statusText.setTextColor(Color.parseColor("#EF5350"));
                statusText.setText("Ошибка приёма: " + errMsg);
            });
        }
    }

    @SuppressWarnings("deprecation")
    private File saveIncomingFile(String fileName, InputStream bodyStream, long contentLength, boolean chunked) throws IOException {
        File targetDir = null;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File dir = new File(downloadsDir, "LanShare");
            if (dir.exists() || dir.mkdirs()) {
                targetDir = dir;
            }
        }
        if (targetDir == null) {
            targetDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        }
        if (targetDir == null) {
            targetDir = getFilesDir();
        }

        File outFile = new File(targetDir, fileName);
        try (OutputStream out = new FileOutputStream(outFile)) {
            if (chunked) {
                copyChunked(bodyStream, out);
            } else if (contentLength >= 0) {
                copyExact(bodyStream, out, contentLength);
            } else {
                copyStream(bodyStream, out);
            }
        }
        return outFile;
    }

    private void copyChunked(InputStream in, OutputStream out) throws IOException {
        while (true) {
            String sizeLine = readLineAscii(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            int chunkSize = Integer.parseInt(sizeLine.trim(), 16);
            if (chunkSize == 0) {
                readLineAscii(in);
                break;
            }
            copyExact(in, out, chunkSize);
            readLineAscii(in);
        }
        out.flush();
    }

    private void copyExact(InputStream in, OutputStream out, long length) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long remaining = length;
        while (remaining > 0) {
            int toRead = (int) Math.min(buf.length, remaining);
            int n = in.read(buf, 0, toRead);
            if (n == -1) break;
            out.write(buf, 0, n);
            remaining -= n;
        }
        out.flush();
    }

    private void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        out.flush();
    }

    private String readLineAscii(InputStream input) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        while (true) {
            int b = input.read();
            if (b == -1) return baos.size() == 0 ? null : baos.toString("ISO-8859-1");
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        return baos.toString("ISO-8859-1");
    }

    private void sendHttpResponse(OutputStream out, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 " + code + " " + body + "\r\nContent-Length: " + bytes.length + "\r\nConnection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        running = false;
        executor.shutdownNow();
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) {
        }
    }
}
