package com.isatvhd.box;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;

public final class HlsQueue {

    private static final String TAG = "ISATVHD_HLS";

    private static final int CONNECT_TIMEOUT = 20000;
    private static final int READ_TIMEOUT = 30000;

    private static final long ERROR_DELAY = 3000;
    private static final long POLL_INTERVAL = 1000;

    private static final double MAX_SEGMENT_DURATION = 13.0;

    private static final String USER_AGENT =
        "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 "
        + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    public interface Listener {
        void ready(String localUrl);
        void message(String msg);
    }

    private final String sourceUrl;
    private final File workDir;
    private final File segmentDir;
    private final File manifestFile;
    private final Listener listener;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean readySent = new AtomicBoolean(false);

    private final Object lock = new Object();

    private final TreeMap<Long, Segment> pending = new TreeMap<>();
    private final TreeMap<Long, File> completed = new TreeMap<>();
    private final TreeMap<Long, Segment> completedMetadata =
        new TreeMap<>();

    private volatile String lastError = "";
    private volatile long nextSequence = -1;
    private volatile long highestServedSequence = -1;

    private volatile ServerSocket serverSocket;
    private volatile ExecutorService executor;
    private volatile Thread workerThread;
    private volatile Thread serverThread;
    private volatile int serverPort = -1;

    private volatile boolean endList = false;

    public HlsQueue(String source, File dir, Listener callback) {
        if (source == null || source.trim().isEmpty()) {
            throw new IllegalArgumentException("Yayın adresi boş.");
        }

        if (dir == null) {
            throw new IllegalArgumentException("HLS klasörü boş.");
        }

        sourceUrl = source.trim();
        workDir = dir;
        segmentDir = new File(workDir, "segments");
        manifestFile = new File(workDir, "live.m3u8");
        listener = callback;
    }

    public void start() throws Exception {
        if (running.get()) {
            stopAndClean();
        }

        if (!workDir.exists() && !workDir.mkdirs()) {
            throw new IOException("HLS klasörü oluşturulamadı.");
        }

        if (!segmentDir.exists() && !segmentDir.mkdirs()) {
            throw new IOException("TS klasörü oluşturulamadı.");
        }

        cleanCurrentFiles();

        synchronized (lock) {
            pending.clear();
            completed.clear();
            completedMetadata.clear();

            nextSequence = -1;
            highestServedSequence = -1;
            endList = false;
        }

        lastError = "";
        readySent.set(false);
        running.set(true);

        try {
            startHttpServer();

            message("HLS kuyruğu başlatıldı.");
            message("İlk kaynak URL kontrol ediliyor.");

            workerThread = new Thread(
                this::downloadLoop,
                "ISATVHD-HLS-Downloader"
            );

            workerThread.start();

        } catch (Exception e) {
            running.set(false);
            closeServer();
            throw e;
        }
    }

    public void stopAndClean() {
        running.set(false);

        Thread worker = workerThread;

        if (worker != null) {
            worker.interrupt();
        }

        closeServer();

        ExecutorService pool = executor;
        executor = null;

        if (pool != null) {
            pool.shutdownNow();
        }

        synchronized (lock) {
            pending.clear();
            completed.clear();
            completedMetadata.clear();

            nextSequence = -1;
            highestServedSequence = -1;
            endList = false;
        }

        cleanCurrentFiles();

        readySent.set(false);

        workerThread = null;
        serverThread = null;

        message("HLS kuyruğu durduruldu.");
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean isReady() {
        return readySent.get();
    }

    public String getLastError() {
        return lastError;
    }

    public String getPlayerUrl() {
        if (serverPort < 0) return null;

        return "http://127.0.0.1:" + serverPort + "/live.m3u8";
    }

    /*
     * ÖNEMLİ:
     *
     * Her yeni çevrim ilk kaynak URL'den başlar.
     * Aynı M3U8 listesindeki segmentler bitene kadar
     * kaynak URL yeniden çağrılmaz.
     *
     * Segment hatasında 3 saniye beklenir ve döngü
     * yeniden ilk kaynak URL'ye döner.
     */
    private void downloadLoop() {
        while (running.get()) {
            try {
                message("İlk kaynak URL'den M3U8 alınıyor.");

                Playlist playlist = getPlaylist(sourceUrl);

                if (playlist == null || playlist.segments.isEmpty()) {
                    if (playlist != null && playlist.endList) {
                        endList = true;
                    }

                    sleepInterruptibly(POLL_INTERVAL);
                    continue;
                }

                synchronized (lock) {
                    long minimum = playlist.segments.get(0).sequence;

                    if (nextSequence < 0) {
                        nextSequence = minimum;

                        message("İlk sıra numarası: " + nextSequence);
                    }

                    if (nextSequence < minimum) {
                        message("Kaynak yayın penceresi ilerledi: "
                            + nextSequence + " -> " + minimum);

                        nextSequence = minimum;
                    }

                    for (Segment segment : playlist.segments) {
                        if (segment.sequence >= nextSequence
                                && !completed.containsKey(segment.sequence)) {
                            pending.put(segment.sequence, segment);
                        }
                    }

                    if (playlist.endList) {
                        endList = true;
                    }
                }

                /*
                 * Mevcut M3U8 listesindeki segmentleri
                 * araya bekleme koymadan sırayla indir.
                 */
                while (running.get()) {
                    Segment segment;

                    synchronized (lock) {
                        segment = pending.get(nextSequence);
                    }

                    if (segment == null) {
                        break;
                    }

                    downloadOne(segment);
                }

                if (!running.get()) {
                    break;
                }

                /*
                 * Listedeki segmentler bittiyse yeni liste
                 * almak için kısa süre bekle.
                 */
                sleepInterruptibly(POLL_INTERVAL);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;

            } catch (Exception e) {
                lastError = errorMessage(e);

                message("İNDİRME HATASI: " + lastError);
                message("3 saniye bekleniyor.");

                synchronized (lock) {
                    pending.clear();
                }

                try {
                    sleepInterruptibly(ERROR_DELAY);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }

                /*
                 * Bu noktadan sonra döngünün başına dönülür.
                 * İlk kaynak URL yeniden çağrılır.
                 * Redirect işlemi yeniden takip edilir.
                 */
                message("İlk kaynak URL yeniden çağrılacak.");
            }
        }

        message("HLS indirme işçisi sona erdi.");
    }

    /*
     * Bu metot kaynak M3U8'yi tekrar çağırmaz.
     * Kendisine verilen güncel listedeki TS URL'sini indirir.
     */
    private void downloadOne(Segment segment) throws Exception {
        if (!running.get()) return;

        message("TS indiriliyor: " + segment.sequence);

        File target = new File(
            segmentDir,
            String.format(
                Locale.US,
                "seg_%08d.ts",
                segment.sequence
            )
        );

        File temp = new File(target.getAbsolutePath() + ".part");

        HttpURLConnection connection = null;

        try {
            connection = openConnection(segment.url);

            int response = connection.getResponseCode();

            if (response < 200 || response >= 300) {
                throw new IOException("TS HTTP yanıtı: " + response);
            }

            long total = 0;

            try (
                InputStream input = new BufferedInputStream(
                    connection.getInputStream()
                );
                OutputStream output = new BufferedOutputStream(
                    new FileOutputStream(temp)
                )
            ) {
                byte[] buffer = new byte[65536];
                int count;

                while (running.get()
                        && (count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                    total += count;
                }

                output.flush();
            }

            if (!running.get()) {
                throw new IOException("İndirme durduruldu.");
            }

            if (total < 188) {
                throw new IOException("TS dosyası eksik veya boş.");
            }

            try (InputStream input = new FileInputStream(temp)) {
                if (input.read() != 0x47) {
                    throw new IOException("TS senkronizasyonu geçersiz.");
                }
            }

            if (target.exists() && !target.delete()) {
                throw new IOException("Eski TS dosyası silinemedi.");
            }

            if (!temp.renameTo(target)) {
                throw new IOException("TS dosyası kaydedilemedi.");
            }

            synchronized (lock) {
                if (!running.get()) {
                    target.delete();
                    return;
                }

                completed.put(segment.sequence, target);
                completedMetadata.put(segment.sequence, segment);

                pending.remove(segment.sequence);
                nextSequence = segment.sequence + 1;

                publishManifest();
            }

            lastError = "";

            message("TS tamamlandı: " + segment.sequence
                + " / " + total + " bayt");

            if (readySent.compareAndSet(false, true)) {
                String url = getPlayerUrl();

                message("İlk TS hazır. HLS.js oynatıcı açılıyor.");

                if (listener != null) {
                    try {
                        listener.ready(url);
                    } catch (Exception e) {
                        message("Oynatıcı bildirimi hatası: "
                            + errorMessage(e));
                    }
                }
            }

        } finally {
            if (connection != null) {
                connection.disconnect();
            }

            if (temp.exists()) {
                temp.delete();
            }
        }
    }

    /*
     * İlk URL'deki HTTP redirect otomatik takip edilir.
     * M3U8 içindeki göreli TS adresleri son URL'ye göre çözülür.
     */
    private Playlist getPlaylist(String url) throws Exception {
        HttpResult result = request(url);

        String text = new String(
            result.data,
            StandardCharsets.UTF_8
        );

        if (!text.trim().startsWith("#EXTM3U")) {
            throw new IOException("Kaynak geçerli M3U8 değil.");
        }

        if (text.contains("#EXT-X-STREAM-INF")) {
            List<Variant> variants = parseVariants(
                text,
                result.finalUrl
            );

            if (variants.isEmpty()) {
                throw new IOException("Master M3U8 içinde yayın yok.");
            }

            variants.sort(
                (a, b) -> Long.compare(b.bandwidth, a.bandwidth)
            );

            message("Master M3U8 içinden en yüksek bant genişlikli yayın seçildi.");

            return getPlaylist(variants.get(0).url);
        }

        return parseMediaPlaylist(text, result.finalUrl);
    }

    private List<Variant> parseVariants(
            String text,
            String baseUrl
    ) throws Exception {

        List<Variant> variants = new ArrayList<>();

        String[] lines = text.split("\\r?\\n");

        long bandwidth = 0;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();

            if (!line.startsWith("#EXT-X-STREAM-INF:")) {
                continue;
            }

            Matcher matcher = Pattern.compile(
                "BANDWIDTH=(\\d+)"
            ).matcher(line);

            bandwidth = matcher.find()
                ? Long.parseLong(matcher.group(1))
                : 0;

            for (int j = i + 1; j < lines.length; j++) {
                String candidate = lines[j].trim();

                if (!candidate.isEmpty()
                        && !candidate.startsWith("#")) {

                    variants.add(
                        new Variant(
                            bandwidth,
                            resolveUrl(baseUrl, candidate)
                        )
                    );

                    i = j;
                    break;
                }
            }
        }

        return variants;
    }

    private Playlist parseMediaPlaylist(
            String text,
            String baseUrl
    ) throws Exception {

        Playlist playlist = new Playlist();

        long sequence = 0;
        double duration = 6.0;

        Matcher mediaSequence = Pattern.compile(
            "#EXT-X-MEDIA-SEQUENCE:(\\d+)"
        ).matcher(text);

        if (mediaSequence.find()) {
            sequence = Long.parseLong(mediaSequence.group(1));
        }

        playlist.endList = text.contains("#EXT-X-ENDLIST");

        if (text.contains("#EXT-X-BYTERANGE:")) {
            throw new IOException("HLS BYTERANGE desteklenmiyor.");
        }

        if (text.contains("#EXT-X-MAP:")) {
            throw new IOException("fMP4 HLS desteklenmiyor; TS gerekli.");
        }

        if (text.contains("#EXT-X-KEY:")) {
            Matcher keys = Pattern.compile(
                "METHOD=([^,\\s]+)"
            ).matcher(text);

            while (keys.find()) {
                String method = keys.group(1);

                if (!"NONE".equalsIgnoreCase(method)) {
                    throw new IOException(
                        "Şifreli HLS desteklenmiyor: " + method
                    );
                }
            }
        }

        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();

            if (line.isEmpty()) continue;

            if (line.startsWith("#EXTINF:")) {
                Matcher extinf = Pattern.compile(
                    "#EXTINF:([0-9]+(?:\\.[0-9]+)?)"
                ).matcher(line);

                if (extinf.find()) {
                    duration = Double.parseDouble(extinf.group(1));
                }

                if (duration > MAX_SEGMENT_DURATION) {
                    throw new IOException(
                        "Segment süresi 13 saniyeyi aşıyor: "
                        + duration + " saniye"
                    );
                }

                continue;
            }

            if (line.startsWith("#")) continue;

            Segment segment = new Segment();

            segment.sequence = sequence++;
            segment.url = resolveUrl(baseUrl, line);
            segment.duration = duration;

            playlist.segments.add(segment);

            playlist.targetDuration = Math.max(
                playlist.targetDuration,
                duration
            );

            duration = 6.0;
        }

        return playlist;
    }

    private HttpResult request(String url) throws Exception {
        HttpURLConnection connection = null;

        try {
            connection = openConnection(url);

            int status = connection.getResponseCode();

            if (status < 200 || status >= 300) {
                throw new IOException("M3U8 HTTP yanıtı: " + status);
            }

            ByteArrayOutputStream output = new ByteArrayOutputStream();

            try (
                InputStream input = new BufferedInputStream(
                    connection.getInputStream()
                )
            ) {
                byte[] buffer = new byte[32768];
                int count;

                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
            }

            HttpResult result = new HttpResult();

            result.data = output.toByteArray();
            result.finalUrl = connection.getURL().toString();

            return result;

        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private HttpURLConnection openConnection(String url)
            throws Exception {

        HttpURLConnection connection =
            (HttpURLConnection) new URL(url).openConnection();

        connection.setConnectTimeout(CONNECT_TIMEOUT);
        connection.setReadTimeout(READ_TIMEOUT);

        connection.setInstanceFollowRedirects(true);
        connection.setRequestMethod("GET");
        connection.setUseCaches(false);

        connection.setRequestProperty("User-Agent", USER_AGENT);

        return connection;
    }

    private String resolveUrl(String base, String relative)
            throws Exception {
        return new URL(new URL(base), relative).toString();
    }

    /*
     * Manifest yalnızca tamamlanmış TS dosyalarını içerir.
     */
    private void publishManifest() throws Exception {
        if (completed.isEmpty()) return;

        StringBuilder content = new StringBuilder();

        content.append("#EXTM3U\n");
        content.append("#EXT-X-VERSION:3\n");

        double targetDuration = 1.0;

        for (Segment segment : completedMetadata.values()) {
            targetDuration = Math.max(
                targetDuration,
                segment.duration
            );
        }

        content.append("#EXT-X-TARGETDURATION:")
            .append((int) Math.ceil(targetDuration))
            .append("\n");

        content.append("#EXT-X-MEDIA-SEQUENCE:")
            .append(completed.firstKey())
            .append("\n");

        for (Map.Entry<Long, File> entry : completed.entrySet()) {
            Segment segment = completedMetadata.get(entry.getKey());

            double duration = segment == null
                ? 6.0
                : segment.duration;

            content.append(String.format(
                Locale.US,
                "#EXTINF:%.3f,\n",
                duration
            ));

            content.append("segments/")
                .append(entry.getValue().getName())
                .append("\n");
        }

        File temp = new File(
            manifestFile.getAbsolutePath() + ".tmp"
        );

        try (
            OutputStream output = new FileOutputStream(temp)
        ) {
            output.write(
                content.toString().getBytes(StandardCharsets.UTF_8)
            );

            output.flush();
        }

        if (!temp.renameTo(manifestFile)) {
            throw new IOException(
                "Manifest atomik olarak yayımlanamadı."
            );
        }

        if (!manifestFile.isFile()
                || manifestFile.length() == 0) {
            throw new IOException(
                "Yayımlanan manifest doğrulanamadı."
            );
        }
    }

    private void startHttpServer() throws Exception {
        serverSocket = new ServerSocket(
            0,
            50,
            InetAddress.getByName("127.0.0.1")
        );

        serverPort = serverSocket.getLocalPort();

        executor = Executors.newCachedThreadPool();

        serverThread = new Thread(() -> {
            while (running.get()) {
                try {
                    Socket socket = serverSocket.accept();

                    ExecutorService pool = executor;

                    if (pool == null) {
                        socket.close();
                        break;
                    }

                    pool.execute(() -> handleClient(socket));

                } catch (Exception e) {
                    if (running.get()) {
                        message(
                            "Yerel sunucu hatası: " + errorMessage(e)
                        );
                    }
                }
            }
        }, "ISATVHD-HLS-HTTP");

        serverThread.start();
    }

    private void handleClient(Socket socket) {
        try (
            Socket client = socket;
            InputStream input = client.getInputStream();
            OutputStream output = client.getOutputStream()
        ) {
            client.setSoTimeout(15000);

            String request = readRequest(input);

            if (request.isEmpty()) return;

            String[] first = request.split("\r\n")[0].split(" ");

            if (first.length < 2) return;

            String path = first[1];

            if (path.equals("/live.m3u8") || path.equals("/")) {
                sendManifest(output);

            } else if (path.startsWith("/segments/")) {
                String name = path.substring(
                    "/segments/".length()
                );

                if (!name.matches("seg_\\d{8}\\.ts")) {
                    sendResponse(
                        output,
                        404,
                        "text/plain",
                        new byte[0]
                    );

                    return;
                }

                sendSegment(output, name);

            } else if (path.equals("/status")) {
                sendStatus(output);

            } else {
                sendResponse(
                    output,
                    404,
                    "text/plain",
                    new byte[0]
                );
            }

        } catch (Exception e) {
            message("HTTP istemci hatası: " + errorMessage(e));
        }
    }

    private String readRequest(InputStream input) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        int state = 0;

        while (output.size() < 16384) {
            int value = input.read();

            if (value == -1) break;

            output.write(value);

            if (value == '\r' && state == 0) {
                state = 1;
            } else if (value == '\n' && state == 1) {
                state = 2;
            } else if (value == '\r' && state == 2) {
                state = 3;
            } else if (value == '\n' && state == 3) {
                break;
            } else {
                state = 0;
            }
        }

        return output.toString("UTF-8");
    }

    private void sendManifest(OutputStream output) throws Exception {
        byte[] data;

        synchronized (lock) {
            if (!manifestFile.exists()) {
                sendResponse(
                    output,
                    503,
                    "application/vnd.apple.mpegurl",
                    "#EXTM3U\n".getBytes(StandardCharsets.UTF_8)
                );

                return;
            }

            try (
                InputStream input = new FileInputStream(manifestFile)
            ) {
                data = readAll(input);
            }
        }

        sendResponse(
            output,
            200,
            "application/vnd.apple.mpegurl",
            data
        );
    }

    /*
     * HLS.js segment isteği geldiğinde segmentin sırası
     * oynatıcı tarafından istenmiş kabul edilir.
     *
     * İstenen segmentin gerisinde en fazla iki eski
     * segment tutulur. Gelecekteki indirilmiş segmentlere
     * dokunulmaz.
     */
    private void sendSegment(
            OutputStream output,
            String name
    ) throws Exception {

        File file = new File(segmentDir, name);

        if (!file.isFile()) {
            sendResponse(
                output,
                503,
                "video/mp2t",
                new byte[0]
            );

            return;
        }

        byte[] data;

        try (
            InputStream input = new FileInputStream(file)
        ) {
            data = readAll(input);
        }

        sendResponse(
            output,
            200,
            "video/mp2t",
            data
        );

        Matcher matcher = Pattern.compile(
            "seg_(\\d{8})\\.ts"
        ).matcher(name);

        if (matcher.matches()) {
            long sequence = Long.parseLong(matcher.group(1));

            prunePlayedSegments(sequence);
        }
    }

    private void prunePlayedSegments(long requestedSequence) {
        synchronized (lock) {
            if (requestedSequence > highestServedSequence) {
                highestServedSequence = requestedSequence;
            }

            long keepFrom = highestServedSequence - 10;

            if (keepFrom < 0) return;

            boolean changed = false;

            Iterator<Map.Entry<Long, File>> iterator =
                completed.entrySet().iterator();

            while (iterator.hasNext()) {
                Map.Entry<Long, File> entry = iterator.next();

                long sequence = entry.getKey();

                if (sequence < keepFrom) {
                    File file = entry.getValue();

                    if (file.exists()) {
                        file.delete();
                    }

                    completedMetadata.remove(sequence);
                    iterator.remove();

                    changed = true;
                }
            }

            if (changed) {
                try {
                    publishManifest();
                    message(
                        "Eski oynatılmış TS temizlendi. "
                        + "Korunan eski segment sayısı: 10"
                    );
                } catch (Exception e) {
                    message(
                        "Manifest güncelleme hatası: "
                        + errorMessage(e)
                    );
                }
            }
        }
    }

    private void sendStatus(OutputStream output) throws Exception {
        int count;

        synchronized (lock) {
            count = completed.size();
        }

        String json = "{"
            + "\"ready\":" + readySent.get() + ","
            + "\"segments\":" + count + ","
            + "\"running\":" + running.get()
            + "}";

        sendResponse(
            output,
            200,
            "application/json",
            json.getBytes(StandardCharsets.UTF_8)
        );
    }

    private byte[] readAll(InputStream input) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        byte[] buffer = new byte[65536];
        int count;

        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
        }

        return output.toByteArray();
    }

    private void sendResponse(
        OutputStream output,
        int status,
        String type,
        byte[] body
    ) throws Exception {

        String reason = status == 200
            ? "OK"
            : status == 404
                ? "Not Found"
                : "Service Unavailable";

        String headers =
            "HTTP/1.1 " + status + " " + reason + "\r\n"
            + "Content-Type: " + type + "\r\n"
            + "Content-Length: " + body.length + "\r\n"
            + "Cache-Control: no-store\r\n"
            + "Connection: close\r\n"
            + "Access-Control-Allow-Origin: *\r\n\r\n";

        output.write(headers.getBytes(StandardCharsets.UTF_8));
        output.write(body);
        output.flush();
    }

    private void closeServer() {
        ServerSocket server = serverSocket;
        serverSocket = null;

        if (server != null) {
            try {
                server.close();
            } catch (Exception ignored) {
            }
        }

        serverPort = -1;
    }

    private void cleanCurrentFiles() {
        if (segmentDir.exists()) {
            File[] files = segmentDir.listFiles();

            if (files != null) {
                for (File file : files) {
                    if (file.isFile()
                            && (file.getName().endsWith(".ts")
                            || file.getName().endsWith(".part"))) {
                        file.delete();
                    }
                }
            }
        }

        if (manifestFile.exists()) {
            manifestFile.delete();
        }

        File tempManifest = new File(
            manifestFile.getAbsolutePath() + ".tmp"
        );

        if (tempManifest.exists()) {
            tempManifest.delete();
        }
    }

    private void sleepInterruptibly(long millis)
            throws InterruptedException {
        Thread.sleep(millis);
    }

    private void message(String text) {
        android.util.Log.d(TAG, text);

        if (listener != null) {
            try {
                listener.message(text);
            } catch (Exception ignored) {
            }
        }
    }

    private String errorMessage(Exception e) {
        return e.getMessage() == null
            ? e.getClass().getSimpleName()
            : e.getMessage();
    }

    private static final class HttpResult {
        byte[] data;
        String finalUrl;
    }

    private static final class Segment {
        long sequence;
        String url;
        double duration = 6.0;
    }

    private static final class Variant {
        long bandwidth;
        String url;

        Variant(long bandwidth, String url) {
            this.bandwidth = bandwidth;
            this.url = url;
        }
    }

    private static final class Playlist {
        List<Segment> segments = new ArrayList<>();
        boolean endList;
        double targetDuration = 6.0;
    }
}
