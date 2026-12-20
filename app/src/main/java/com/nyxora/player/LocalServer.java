package com.nyxora.player;

import android.content.Context;
import android.content.res.AssetManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/**
 * Tiny private HTTP engine for the phone. It only listens on 127.0.0.1 and
 * serves the same interface and API the desktop app uses.
 */
public class LocalServer {
    private static final String[] ALLOWED_EXT = {
            ".mp3", ".m4a", ".m4b", ".aac", ".wav", ".ogg", ".oga", ".opus",
            ".flac", ".webm", ".weba", ".mp4", ".aiff", ".aif", ".wma"
    };

    private final AssetManager assets;
    private final File filesDir;
    private final File mediaDir;
    private final File dataDir;
    private final File libFile;
    private final Object lock = new Object();
    private ServerSocket socket;
    private Thread acceptThread;
    private volatile boolean running;

    public LocalServer(Context ctx) {
        this.assets = ctx.getAssets();
        this.filesDir = ctx.getFilesDir();
        this.mediaDir = new File(filesDir, "media");
        this.dataDir = filesDir;
        this.libFile = new File(filesDir, "library.json");
        if (!mediaDir.exists()) mediaDir.mkdirs();
        if (!libFile.exists()) {
            try {
                writeText(libFile, "[]");
            } catch (IOException ignored) {
            }
        }
    }

    public int start() {
        try {
            socket = new ServerSocket(0, 60, InetAddress.getByName("127.0.0.1"));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        final Socket s = socket.accept();
                        Thread t = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                handle(s);
                            }
                        });
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException e) {
                        if (!running) break;
                    }
                }
            }
        });
        acceptThread.setDaemon(true);
        acceptThread.start();
        return socket.getLocalPort();
    }

    public void stop() {
        running = false;
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------ HTTP

    private void handle(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(20000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 65536);
            BufferedOutputStream out = new BufferedOutputStream(s.getOutputStream(), 65536);

            String line = readLine(in);
            if (line == null || line.isEmpty()) return;
            String[] parts = line.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String target = parts[1];

            HashMap<String, String> headers = new HashMap<>();
            while (true) {
                String h = readLine(in);
                if (h == null || h.isEmpty()) break;
                int i = h.indexOf(':');
                if (i > 0) {
                    headers.put(h.substring(0, i).trim().toLowerCase(Locale.US), h.substring(i + 1).trim());
                }
            }

            int q = target.indexOf('?');
            String path = q >= 0 ? target.substring(0, q) : target;
            HashMap<String, String> query = q >= 0 ? parseQuery(target.substring(q + 1)) : new HashMap<String, String>();
            try {
                path = URLDecoder.decode(path, "UTF-8");
            } catch (Exception ignored) {
            }

            route(method, path, query, headers, in, out);
            out.flush();
        } catch (Exception ignored) {
        }
    }

    private void route(String method, String path, HashMap<String, String> query,
                       HashMap<String, String> headers, InputStream in, OutputStream out) throws Exception {
        if (path.equals("/") || path.equals("/index.html")) {
            sendAsset(out, "app/index.html", "text/html; charset=utf-8");
        } else if (path.startsWith("/app/")) {
            String name = path.substring(5);
            if (name.contains("..") || name.contains("/") || name.contains("\\")) {
                sendText(out, 404, "Not found");
            } else {
                sendAsset(out, "app/" + name, mimeFor(name));
            }
        } else if (path.equals("/api/songs")) {
            synchronized (lock) {
                sendJson(out, readLibraryLocked());
            }
        } else if (path.equals("/api/upload")) {
            handleUpload(query, headers, in, out);
        } else if (path.equals("/api/update")) {
            handleUpdate(new String(readBody(in, headers), StandardCharsets.UTF_8), out);
        } else if (path.equals("/api/delete")) {
            handleDelete(query, out);
        } else if (path.equals("/api/search")) {
            handleSearch(query, out);
        } else if (path.equals("/api/import")) {
            handleImport(query, out);
        } else if (path.equals("/api/open-folder") || path.equals("/api/_log")) {
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            sendJson(out, ok);
        } else if (path.startsWith("/media/")) {
            handleMedia(path.substring(7), headers, out, !method.equals("HEAD"));
        } else {
            sendText(out, 404, "Not found");
        }
    }

    // ------------------------------------------------------------------ API

    private void handleUpload(HashMap<String, String> query, HashMap<String, String> headers,
                              InputStream in, OutputStream out) throws Exception {
        String rawName = query.get("name");
        if (rawName == null || rawName.isEmpty()) rawName = "song.mp3";
        int slash = Math.max(rawName.lastIndexOf('/'), rawName.lastIndexOf('\\'));
        String name = slash >= 0 ? rawName.substring(slash + 1) : rawName;
        if (name.isEmpty()) name = "song.mp3";

        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot).toLowerCase(Locale.US) : "";
        if (!Arrays.asList(ALLOWED_EXT).contains(ext)) {
            sendError(out, "Unsupported file type: " + ext);
            return;
        }

        long len = parseLong(headers.get("content-length"), -1);
        if (len <= 0) {
            sendError(out, "Empty upload");
            return;
        }

        String id = UUID.randomUUID().toString().replace("-", "");
        String file = id + ext;
        File dest = new File(mediaDir, file);
        try (FileOutputStream fos = new FileOutputStream(dest)) {
            byte[] buf = new byte[65536];
            long left = len;
            while (left > 0) {
                int r = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (r < 0) break;
                fos.write(buf, 0, r);
                left -= r;
            }
        }
        if (!dest.exists() || dest.length() <= 0) {
            dest.delete();
            sendError(out, "Empty upload");
            return;
        }

        JSONObject item = new JSONObject();
        item.put("id", id);
        item.put("file", file);
        item.put("name", name);
        item.put("title", dot >= 0 ? name.substring(0, dot) : name);
        item.put("artist", "");
        item.put("album", "");
        item.put("art", "");
        item.put("favorite", false);
        item.put("added", nowIso());
        item.put("size", dest.length());
        item.put("duration", 0);
        item.put("edited", false);

        synchronized (lock) {
            JSONArray lib = readLibraryLocked();
            lib.put(item);
            writeLibraryLocked(lib);
        }
        sendJson(out, item);
    }

    private void handleUpdate(String body, OutputStream out) throws Exception {
        JSONObject patch;
        try {
            patch = new JSONObject(body);
        } catch (Exception e) {
            sendError(out, "Bad request");
            return;
        }
        String id = patch.optString("id", "");
        if (id.isEmpty()) {
            sendError(out, "Bad request");
            return;
        }
        synchronized (lock) {
            JSONArray lib = readLibraryLocked();
            JSONObject found = findById(lib, id);
            if (found == null) {
                sendError(out, "Song not found");
                return;
            }
            String[] keys = {"title", "artist", "album", "favorite", "duration", "edited", "art"};
            for (String k : keys) {
                if (!patch.has(k) || patch.isNull(k)) continue;
                if (k.equals("art")) {
                    String art = String.valueOf(patch.get(k));
                    found.put(k, art.length() > 3000000 ? "" : art);
                } else {
                    found.put(k, patch.get(k));
                }
            }
            writeLibraryLocked(lib);
            sendJson(out, found);
        }
    }

    private void handleDelete(HashMap<String, String> query, OutputStream out) throws Exception {
        String id = query.get("id");
        if (id == null) id = "";
        boolean hit = false;
        synchronized (lock) {
            JSONArray lib = readLibraryLocked();
            for (int i = lib.length() - 1; i >= 0; i--) {
                JSONObject o = lib.optJSONObject(i);
                if (o == null || !id.equals(o.optString("id", ""))) continue;
                String file = o.optString("file", "");
                if (!file.isEmpty()) {
                    new File(mediaDir, new File(file).getName()).delete();
                }
                lib.remove(i);
                hit = true;
            }
            if (!hit) {
                sendError(out, "Song not found");
                return;
            }
            writeLibraryLocked(lib);
        }
        JSONObject ok = new JSONObject();
        ok.put("ok", true);
        sendJson(out, ok);
    }

    private void handleSearch(HashMap<String, String> query, OutputStream out) throws Exception {
        String q = query.get("q");
        q = q == null ? "" : q.trim();
        if (q.length() < 2) {
            sendError(out, "Type at least two letters");
            return;
        }
        try {
            JSONObject res = new JSONObject();
            res.put("results", SoundCloud.search(q, 15, dataDir));
            sendJson(out, res);
        } catch (Exception e) {
            sendError(out, message(e));
        }
    }

    private void handleImport(HashMap<String, String> query, OutputStream out) throws Exception {
        String url = query.get("url");
        url = url == null ? "" : url.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            sendError(out, "Paste a full http(s) link to an audio file");
            return;
        }
        try {
            JSONObject item = SoundCloud.importAny(url, mediaDir, dataDir);
            synchronized (lock) {
                JSONArray lib = readLibraryLocked();
                lib.put(item);
                writeLibraryLocked(lib);
            }
            sendJson(out, item);
        } catch (Exception e) {
            sendError(out, message(e));
        }
    }

    private void addToLibrary(JSONObject item) throws Exception {
        synchronized (lock) {
            JSONArray lib = readLibraryLocked();
            lib.put(item);
            writeLibraryLocked(lib);
        }
    }

    private void handleMedia(String file, HashMap<String, String> headers, OutputStream out, boolean body) throws Exception {
        int slash = Math.max(file.lastIndexOf('/'), file.lastIndexOf('\\'));
        if (slash >= 0) file = file.substring(slash + 1);
        if (file.isEmpty() || file.contains("..")) {
            sendText(out, 404, "Not found");
            return;
        }
        File f = new File(mediaDir, file);
        if (!f.isFile()) {
            sendText(out, 404, "Not found");
            return;
        }

        long len = f.length();
        long start = 0, end = len - 1;
        boolean partial = false;
        String range = headers.get("range");
        if (range != null && range.startsWith("bytes=")) {
            String spec = range.substring(6).trim();
            int comma = spec.indexOf(',');
            if (comma >= 0) spec = spec.substring(0, comma);
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    String a = spec.substring(0, dash).trim();
                    String b = spec.substring(dash + 1).trim();
                    if (a.isEmpty()) {
                        long suffix = Long.parseLong(b);
                        start = Math.max(0, len - suffix);
                    } else {
                        start = Long.parseLong(a);
                        if (!b.isEmpty()) end = Math.min(len - 1, Long.parseLong(b));
                    }
                    if (start < 0) start = 0;
                    if (end >= len) end = len - 1;
                    if (start > end || start >= len) {
                        String h = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + len + "\r\nConnection: close\r\n\r\n";
                        out.write(h.getBytes("US-ASCII"));
                        return;
                    }
                    partial = true;
                } catch (NumberFormatException e) {
                    partial = false;
                    start = 0;
                    end = len - 1;
                }
            }
        }

        long count = end - start + 1;
        StringBuilder h = new StringBuilder();
        h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: ").append(mimeFor(file)).append("\r\n");
        h.append("Accept-Ranges: bytes\r\n");
        if (partial) {
            h.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(len).append("\r\n");
        }
        h.append("Content-Length: ").append(count).append("\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes("US-ASCII"));
        if (!body) return;

        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            byte[] buf = new byte[65536];
            long left = count;
            while (left > 0) {
                int r = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (r < 0) break;
                out.write(buf, 0, r);
                left -= r;
            }
            out.flush();
        }
    }

    // ------------------------------------------------------------------ library

    private JSONArray readLibraryLocked() {
        try {
            String raw = readText(libFile);
            if (raw == null || raw.trim().isEmpty()) return new JSONArray();
            return new JSONArray(raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void writeLibraryLocked(JSONArray lib) throws IOException {
        writeText(libFile, lib.toString());
    }

    private static JSONObject findById(JSONArray lib, String id) {
        for (int i = 0; i < lib.length(); i++) {
            JSONObject o = lib.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", ""))) return o;
        }
        return null;
    }

    // ------------------------------------------------------------------ responses

    private void sendJson(OutputStream out, JSONObject obj) throws IOException {
        sendJsonArrayRaw(out, obj.toString());
    }

    private void sendJson(OutputStream out, JSONArray arr) throws IOException {
        sendJsonArrayRaw(out, arr.toString());
    }

    private void sendJsonArrayRaw(OutputStream out, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String h = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes("US-ASCII"));
        out.write(body);
    }

    private void sendError(OutputStream out, String msg) throws Exception {
        JSONObject e = new JSONObject();
        e.put("error", msg);
        sendJson(out, e);
    }

    private void sendText(OutputStream out, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        String h = "HTTP/1.1 " + status + " Error\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes("US-ASCII"));
        out.write(body);
    }

    private void sendAsset(OutputStream out, String assetPath, String type) throws IOException {
        byte[] data;
        try (InputStream is = assets.open(assetPath)) {
            data = readAll(is);
        } catch (IOException e) {
            sendText(out, 404, "Not found");
            return;
        }
        String h = "HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\nContent-Length: " + data.length
                + "\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes("US-ASCII"));
        out.write(data);
    }

    // ------------------------------------------------------------------ helpers

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("UTF-8");
    }

    private static byte[] readBody(InputStream in, HashMap<String, String> headers) throws IOException {
        long len = parseLong(headers.get("content-length"), -1);
        limit(len);
        if (len < 0) return readAll(in);
        byte[] data = new byte[(int) len];
        int off = 0;
        while (off < data.length) {
            int r = in.read(data, off, data.length - off);
            if (r < 0) break;
            off += r;
        }
        return data;
    }

    private static void limit(long len) throws IOException {
        if (len > 10L * 1024 * 1024) throw new IOException("Request too large");
    }

    private static long parseLong(String s, long fallback) {
        if (s == null) return fallback;
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static HashMap<String, String> parseQuery(String q) {
        HashMap<String, String> map = new HashMap<>();
        for (String pair : q.split("&")) {
            if (pair.isEmpty()) continue;
            int i = pair.indexOf('=');
            String k = i >= 0 ? pair.substring(0, i) : pair;
            String v = i >= 0 ? pair.substring(i + 1) : "";
            try {
                map.put(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return map;
    }

    static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int r;
        while ((r = is.read(buf)) != -1) b.write(buf, 0, r);
        return b.toByteArray();
    }

    static String readText(File f) throws IOException {
        try (InputStream is = new java.io.FileInputStream(f)) {
            return new String(readAll(is), StandardCharsets.UTF_8);
        }
    }

    static void writeText(File f, String text) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    static String nowIso() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date());
    }

    static String message(Throwable t) {
        String m = t.getMessage();
        return (m == null || m.trim().isEmpty()) ? "Something went wrong" : m;
    }

    static String mimeFor(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html; charset=utf-8";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".woff")) return "font/woff";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a") || n.endsWith(".m4b") || n.endsWith(".mp4")) return "audio/mp4";
        if (n.endsWith(".aac")) return "audio/aac";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".ogg") || n.endsWith(".oga") || n.endsWith(".opus")) return "audio/ogg";
        if (n.endsWith(".flac")) return "audio/flac";
        if (n.endsWith(".webm") || n.endsWith(".weba")) return "audio/webm";
        if (n.endsWith(".aif") || n.endsWith(".aiff")) return "audio/aiff";
        if (n.endsWith(".wma")) return "audio/x-ms-wma";
        return "application/octet-stream";
    }
}
