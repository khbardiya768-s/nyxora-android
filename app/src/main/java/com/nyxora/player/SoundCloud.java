package com.nyxora.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SoundCloud search and track download for the phone build.
 * It only talks to the network when the person searches or adds a link.
 */
final class SoundCloud {
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36";
    private static final String[] ALLOWED = {
            ".mp3", ".m4a", ".m4b", ".aac", ".wav", ".ogg", ".oga", ".opus",
            ".flac", ".webm", ".weba", ".mp4", ".aiff", ".aif", ".wma"
    };
    private static final Pattern CLIENT_ID = Pattern.compile("client_id\\s*[:=]\\s*\"([A-Za-z0-9]{32})\"");
    private static final Pattern ASSET = Pattern.compile("https://a-v2\\.sndcdn\\.com/assets/[A-Za-z0-9_.\\-]+\\.js");
    private static String clientId;

    private SoundCloud() {
    }

    private static class Res {
        final int code;
        final byte[] body;

        Res(int code, byte[] body) {
            this.code = code;
            this.body = body;
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private static Res request(String url, String accept) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setRequestProperty("User-Agent", UA);
            if (accept != null) c.setRequestProperty("Accept", accept);
            int code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            byte[] body = is == null ? new byte[0] : LocalServer.readAll(is);
            if (is != null) is.close();
            return new Res(code, body);
        } finally {
            c.disconnect();
        }
    }

    private static String enc(String s) throws IOException {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    // ------------------------------------------------------------ client id

    private static String clientId(File dataDir, boolean refresh) throws IOException {
        synchronized (SoundCloud.class) {
            if (!refresh && clientId != null && clientId.length() == 32) return clientId;
            File cache = new File(dataDir, "soundcloud.json");
            if (!refresh && cache.isFile()) {
                try {
                    String id = new JSONObject(LocalServer.readText(cache)).optString("client_id", "");
                    if (id.length() == 32) {
                        clientId = id;
                        return id;
                    }
                } catch (Exception ignored) {
                }
            }

            Res home;
            try {
                home = request("https://soundcloud.com/", null);
            } catch (Exception e) {
                throw new IOException("SoundCloud could not be reached. Check your connection.");
            }
            if (home.code != 200) throw new IOException("SoundCloud could not be reached");

            Matcher m = ASSET.matcher(home.text());
            LinkedHashSet<String> set = new LinkedHashSet<>();
            while (m.find()) set.add(m.group());
            List<String> list = new ArrayList<>(set);
            if (list.size() > 14) list = list.subList(list.size() - 14, list.size());

            for (String asset : list) {
                try {
                    Res js = request(asset, null);
                    if (js.code != 200) continue;
                    Matcher cm = CLIENT_ID.matcher(js.text());
                    if (cm.find()) {
                        clientId = cm.group(1);
                        try {
                            JSONObject o = new JSONObject();
                            o.put("client_id", clientId);
                            o.put("saved", LocalServer.nowIso());
                            LocalServer.writeText(cache, o.toString());
                        } catch (Exception ignored) {
                        }
                        return clientId;
                    }
                } catch (Exception ignored) {
                }
            }
            throw new IOException("SoundCloud did not give out a key. Try again in a minute.");
        }
    }

    // ------------------------------------------------------------ lookups

    private static JSONObject resolve(String url, File dataDir, boolean retry) throws IOException {
        String cid = clientId(dataDir, false);
        Res r = request("https://api-v2.soundcloud.com/resolve?url=" + enc(url) + "&client_id=" + cid, "application/json");
        if (retry && (r.code == 401 || r.code == 403 || r.code == 400)) {
            clientId = null;
            clientId(dataDir, true);
            return resolve(url, dataDir, false);
        }
        if (r.code != 200) {
            throw new IOException(r.code == 404
                    ? "SoundCloud has no track at that link"
                    : "SoundCloud answered " + r.code);
        }
        try {
            return new JSONObject(r.text());
        } catch (Exception e) {
            throw new IOException("SoundCloud sent an answer I could not read");
        }
    }

    static JSONArray search(String q, int limit, File dataDir) throws IOException {
        String cid = clientId(dataDir, false);
        Res r = request("https://api-v2.soundcloud.com/search/tracks?q=" + enc(q)
                + "&client_id=" + cid + "&limit=" + limit + "&offset=0", "application/json");
        if (r.code != 200) throw new IOException("Search failed with code " + r.code);
        JSONArray out = new JSONArray();
        try {
            JSONObject root = new JSONObject(r.text());
            JSONArray col = root.optJSONArray("collection");
            if (col == null) return out;
            for (int i = 0; i < col.length(); i++) {
                JSONObject t = col.optJSONObject(i);
                if (t == null) continue;
                if (!"track".equals(t.optString("kind", ""))) continue;
                if (!t.optBoolean("streamable", true)) continue;
                JSONObject o = new JSONObject();
                o.put("title", t.optString("title", "Untitled"));
                JSONObject user = t.optJSONObject("user");
                o.put("artist", user == null ? "" : user.optString("username", ""));
                o.put("duration", t.optLong("duration", 0) / 1000.0);
                o.put("art", artwork(t.optString("artwork_url", "")));
                o.put("url", t.optString("permalink_url", ""));
                out.put(o);
            }
        } catch (Exception e) {
            throw new IOException("Could not read the search results");
        }
        return out;
    }

    // ------------------------------------------------------------ import

    static JSONObject importAny(String url, File mediaDir, File dataDir) throws IOException {
        String host;
        try {
            host = new URL(url).getHost().toLowerCase(Locale.US);
        } catch (Exception e) {
            throw new IOException("That link is not valid");
        }
        boolean sc = host.equals("soundcloud.com") || host.endsWith(".soundcloud.com")
                || host.equals("snd.sc") || host.endsWith(".snd.sc");
        return sc ? importTrack(url, mediaDir, dataDir) : importDirect(url, mediaDir);
    }

    private static JSONObject importTrack(String url, File mediaDir, File dataDir) throws IOException {
        JSONObject track = resolve(url, dataDir, true);
        try {
            if (!"track".equals(track.optString("kind", ""))) {
                throw new IOException("That link is not a SoundCloud track");
            }
            String title = track.optString("title", "SoundCloud track");
            JSONObject user = track.optJSONObject("user");
            String artist = user == null ? "" : user.optString("username", "");
            double duration = track.optLong("duration", 0) / 1000.0;

            JSONObject media = track.optJSONObject("media");
            JSONArray trs = media == null ? null : media.optJSONArray("transcodings");
            if (trs == null || trs.length() == 0) {
                throw new IOException("This track cannot be streamed (it may be private or blocked)");
            }

            JSONObject progressive = null, hls = null, fallback = null;
            for (int i = 0; i < trs.length(); i++) {
                JSONObject t = trs.optJSONObject(i);
                if (t == null) continue;
                JSONObject fmt = t.optJSONObject("format");
                String proto = fmt == null ? "" : fmt.optString("protocol", "");
                String mime = fmt == null ? "" : fmt.optString("mime_type", "");
                if (fallback == null) fallback = t;
                if (progressive == null && "progressive".equals(proto)) progressive = t;
                if (hls == null && mime.contains("mp4")) hls = t;
            }
            if (hls == null) hls = fallback;

            String cid = clientId(dataDir, false);
            String id = UUID.randomUUID().toString().replace("-", "");
            File tmp = new File(mediaDir, id + ".part");
            String ext;
            if (progressive != null) {
                ext = ".mp3";
                download(mediaUrl(progressive, cid), tmp);
            } else {
                ext = ".m4a";
                downloadHls(mediaUrl(hls, cid), tmp);
            }

            long size = tmp.length();
            if (size < 2048) {
                tmp.delete();
                throw new IOException("The stream came back empty");
            }
            String file = id + ext;
            File dest = new File(mediaDir, file);
            if (!tmp.renameTo(dest)) {
                copy(tmp, dest);
                tmp.delete();
            }

            JSONObject item = new JSONObject();
            item.put("id", id);
            item.put("file", file);
            item.put("name", fileName(title, artist, ext));
            item.put("title", title);
            item.put("artist", artist);
            item.put("album", "");
            item.put("art", artData(track.optString("artwork_url", "")));
            item.put("favorite", false);
            item.put("added", LocalServer.nowIso());
            item.put("size", size);
            item.put("duration", duration);
            item.put("edited", false);
            return item;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(LocalServer.message(e));
        }
    }

    private static JSONObject importDirect(String url, File mediaDir) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setRequestProperty("User-Agent", UA);
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("The link answered with " + code);

            String path = new URL(url).getPath();
            int sl = path.lastIndexOf('/');
            String name = sl >= 0 ? path.substring(sl + 1) : path;
            try {
                name = URLDecoder.decode(name, "UTF-8");
            } catch (Exception ignored) {
            }
            if (name.isEmpty()) name = "download";
            int dot = name.lastIndexOf('.');
            String ext = dot >= 0 ? name.substring(dot).toLowerCase(Locale.US) : "";
            if (!Arrays.asList(ALLOWED).contains(ext)) {
                String ct = c.getContentType() == null ? "" : c.getContentType().toLowerCase(Locale.US);
                if (ct.contains("mpeg")) ext = ".mp3";
                else if (ct.contains("mp4") || ct.contains("m4a")) ext = ".m4a";
                else if (ct.contains("ogg") || ct.contains("opus")) ext = ".ogg";
                else if (ct.contains("flac")) ext = ".flac";
                else if (ct.contains("wav")) ext = ".wav";
                else if (ct.contains("webm")) ext = ".webm";
                else throw new IOException("That link is not an audio file");
                if (name.lastIndexOf('.') > 0) name = name.substring(0, name.lastIndexOf('.'));
                name = name + ext;
            }
            name = new File(name).getName();

            String id = UUID.randomUUID().toString().replace("-", "");
            String file = id + ext;
            File dest = new File(mediaDir, file);
            try (InputStream is = c.getInputStream(); FileOutputStream fos = new FileOutputStream(dest)) {
                byte[] buf = new byte[65536];
                int r;
                long total = 0;
                while ((r = is.read(buf)) != -1) {
                    fos.write(buf, 0, r);
                    total += r;
                    if (total > 500L * 1024 * 1024) throw new IOException("That file is larger than 500 MB");
                }
            }
            if (dest.length() <= 0) {
                dest.delete();
                throw new IOException("The link returned an empty file");
            }

            String title = name;
            int d2 = title.lastIndexOf('.');
            if (d2 > 0) title = title.substring(0, d2);
            if (title.length() > 100) title = title.substring(0, 100);
            if (name.length() > 120) name = name.substring(0, 110) + ext;

            JSONObject item = new JSONObject();
            item.put("id", id);
            item.put("file", file);
            item.put("name", name);
            item.put("title", title);
            item.put("artist", "");
            item.put("album", "");
            item.put("art", "");
            item.put("favorite", false);
            item.put("added", LocalServer.nowIso());
            item.put("size", dest.length());
            item.put("duration", 0);
            item.put("edited", false);
            return item;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(LocalServer.message(e));
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ------------------------------------------------------------ streams

    private static String mediaUrl(JSONObject tr, String cid) throws IOException {
        String u = tr.optString("url", "");
        Res r = request(u + (u.contains("?") ? "&" : "?") + "client_id=" + cid, "application/json");
        if (r.code != 200) throw new IOException("SoundCloud answered " + r.code);
        try {
            String s = new JSONObject(r.text()).optString("url", "");
            if (s.isEmpty()) throw new IOException("SoundCloud did not return a stream");
            return s;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("SoundCloud did not return a stream");
        }
    }

    private static void downloadTo(String url, OutputStream os) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setRequestProperty("User-Agent", UA);
            int code = c.getResponseCode();
            if (code != 200 && code != 206) throw new IOException("Download answered " + code);
            try (InputStream is = c.getInputStream()) {
                byte[] buf = new byte[65536];
                int r;
                long total = 0;
                while ((r = is.read(buf)) != -1) {
                    os.write(buf, 0, r);
                    total += r;
                    if (total > 500L * 1024 * 1024) throw new IOException("That file is larger than 500 MB");
                }
            }
        } finally {
            c.disconnect();
        }
    }

    private static void download(String url, File dest) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(dest)) {
            downloadTo(url, fos);
        }
    }

    private static void downloadHls(String playlistUrl, File dest) throws IOException {
        Res r = request(playlistUrl, null);
        if (r.code != 200) throw new IOException("Playlist answered " + r.code);
        String text = r.text();
        try {
            URL base = new URL(playlistUrl);
            try (FileOutputStream fos = new FileOutputStream(dest)) {
                Matcher m = Pattern.compile("#EXT-X-MAP:URI=\"([^\"]+)\"").matcher(text);
                if (m.find()) downloadTo(abs(base, m.group(1)), fos);
                for (String line : text.split("\\r?\\n")) {
                    String s = line.trim();
                    if (s.isEmpty() || s.startsWith("#")) continue;
                    downloadTo(abs(base, s), fos);
                }
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(LocalServer.message(e));
        }
    }

    private static String abs(URL base, String ref) throws Exception {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref;
        return new URL(base, ref).toString();
    }

    // ------------------------------------------------------------ art / names

    private static String artwork(String url) {
        if (url == null || url.isEmpty()) return "";
        return url.replace("-large.", "-t500x500.");
    }

    private static String artData(String url) {
        String full = artwork(url);
        if (full.isEmpty()) return "";
        try {
            Res r = request(full, "image/*");
            if (r.code != 200 || r.body.length < 1024 || r.body.length > 2000000) return "";
            String mime = full.toLowerCase(Locale.US).endsWith(".png") ? "image/png" : "image/jpeg";
            return "data:" + mime + ";base64," + android.util.Base64.encodeToString(r.body, android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    private static String fileName(String title, String artist, String ext) {
        String name = (title + (artist.isEmpty() ? "" : " - " + artist)).trim();
        name = name.replaceAll("[\\\\/:*?\"<>|\\r\\n]", " ").replaceAll("\\s+", " ").trim();
        if (name.isEmpty()) name = "SoundCloud track";
        if (name.length() > 100) name = name.substring(0, 100).trim();
        return name + ext;
    }

    private static void copy(File from, File to) throws IOException {
        try (InputStream is = new java.io.FileInputStream(from); FileOutputStream fos = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            int r;
            while ((r = is.read(buf)) != -1) fos.write(buf, 0, r);
        }
    }
}
