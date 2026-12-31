package stillwave;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import javax.imageio.*;

/** Decodes covers and outlines away from the game thread and keeps a small number of them on the graphics card. */
final class Covers implements AutoCloseable {
    static final int LARGE = 384, SMALL = 48;
    private static final int KEEP = 220, KEEP_LARGE = 8;

    record Pixels(int[] large, int[] small, int tint, float ratio) {}

    static final class Cover {
        private volatile Pixels pixels;
        private GpuTexture large, small;
        private GpuTextureView largeView, smallView;
        private final java.util.function.BooleanSupplier refill;
        private Pixels[] latest;
        private boolean asked;
        volatile int tint;

        Cover(java.util.function.BooleanSupplier refill) { this.refill = refill; }

        /** Null until the picture is ready, or for good when there is none. */
        GpuTextureView view(boolean thumb) {
            var ready = pixels;
            if (ready != null) {
                pixels = null;
                drop();
                small = upload(ready.small, SMALL);
                smallView = RenderSystem.getDevice().createTextureView(small);
                // Rows need only the small one. The large one comes with the first large use.
                if (!thumb) {
                    large = upload(ready.large, LARGE);
                    largeView = RenderSystem.getDevice().createTextureView(large);
                }
                tint = ready.tint;
                asked = false;
            }
            if (!thumb && largeView == null && smallView != null && !asked) asked = refill.getAsBoolean();
            return thumb || largeView == null ? smallView : largeView;
        }

        private static GpuTexture upload(int[] argb, int size) {
            var device = RenderSystem.getDevice();
            var texture = device.createTexture("Stillwave cover", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, size, size, 1, 1);
            try (var image = new NativeImage(size, size, false)) {
                for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) image.setPixel(x, y, argb[y * size + x]);
                image.writeToGpuTexture(device.createCommandEncoder(), texture);
            }
            return texture;
        }

        private void dropLarge() {
            bury(largeView);
            bury(large);
            largeView = null;
            large = null;
        }

        private void drop() {
            dropLarge();
            bury(smallView);
            bury(small);
            smallView = null;
            small = null;
        }
    }

    /** A frame may still be using a texture when it leaves the cache. */
    private static final Deque<Map.Entry<Long, AutoCloseable>> graves = new ArrayDeque<>();
    private static void bury(AutoCloseable old) { if (old != null) graves.add(Map.entry(Deck.now() + 1500, old)); }

    private final Map<String, Cover> covers = new LinkedHashMap<>(64, .75f, true);
    private final Map<String, float[]> outlines = new ConcurrentHashMap<>();
    private final Set<String> asked = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor worker = queue("Stillwave covers"), measurer = queue("Stillwave outline");
    private volatile String wanted = "";

    private static ThreadPoolExecutor queue(String name) {
        // Newest first, so the rows on screen now are served before the ones already scrolled past.
        var tasks = new LinkedBlockingDeque<Runnable>(64) {
            private static final long serialVersionUID = 1;
            @Override public boolean offer(Runnable task) { return offerFirst(task); }
        };
        var pool = new ThreadPoolExecutor(1, 1, 20, TimeUnit.SECONDS, tasks, task -> {
            var thread = new Thread(task, name);
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private boolean run(ThreadPoolExecutor pool, Runnable task) {
        try { pool.execute(task); return true; }
        catch (RejectedExecutionException busy) { return false; }
    }

    Cover of(Library.Track track) {
        if (track == null) return null;
        String key = "file:" + track.file() + track.stamp();
        var known = covers.get(key);
        if (known != null) return known;
        Cover[] made = new Cover[1];
        java.util.function.BooleanSupplier load = () -> run(worker, () -> made[0].pixels = decode(Tags.cover(track.file())));
        made[0] = new Cover(load);
        if (!load.getAsBoolean()) return null;
        put(key, made[0]);
        return made[0];
    }

    Cover live(String identity) { return covers.get("live:" + identity); }

    /** Called from the remote's thread with whatever the system handed over. */
    void receive(String identity, byte[] image, java.util.function.BiConsumer<String, Float> shape) {
        run(worker, () -> {
            var pixels = decode(image);
            if (pixels == null) return;
            shape.accept(identity, pixels.ratio);
            net.minecraft.client.Minecraft.getInstance().execute(() -> {
                String key = "live:" + identity;
                var cover = covers.get(key);
                if (cover == null) {
                    Cover[] made = new Cover[1];
                    Pixels[] latest = {pixels};
                    made[0] = cover = new Cover(() -> { made[0].pixels = latest[0]; return true; });
                    cover.latest = latest;
                    put(key, cover);
                    // Live covers keep their pixels, so only a few stay.
                    var old = covers.keySet().stream().filter(name -> name.startsWith("live:")).toList();
                    for (int i = 0; i < old.size() - 10; i++) covers.remove(old.get(i)).drop();
                } else if (cover.latest != null) cover.latest[0] = pixels;
                cover.pixels = pixels;
            });
        });
    }

    private void put(String key, Cover cover) {
        covers.put(key, cover);
        for (var oldest = covers.entrySet().iterator(); covers.size() > KEEP && oldest.hasNext();) {
            oldest.next().getValue().drop();
            oldest.remove();
        }
    }

    /** Once a frame, on the render thread. */
    void sweep() {
        while (!graves.isEmpty() && graves.getFirst().getKey() < Deck.now()) {
            try { graves.removeFirst().getValue().close(); } catch (Exception ignored) { /* Already gone with the device. */ }
        }
        int large = 0;
        for (var cover : new ArrayList<>(covers.values()).reversed()) if (cover.large != null && ++large > KEEP_LARGE) cover.dropLarge();
    }

    /** The outline of a track, or null while it is being measured. */
    float[] outline(Library.Track track) {
        if (track == null) return null;
        String key = track.file().toString() + track.stamp();
        wanted = key;
        var known = outlines.get(key);
        if (known == null && asked.add(key) && !run(measurer, () -> {
            try {
                var result = Peaks.of(track.file(), () -> !wanted.equals(key));
                if (outlines.size() > 60) outlines.clear();
                if (result != null) outlines.put(key, result);
            } catch (IOException | RuntimeException | LinkageError unreadable) {
                outlines.put(key, new float[0]);
            } finally {
                asked.remove(key);
            }
        })) asked.remove(key);
        return known;
    }

    static Pixels decode(byte[] encoded) {
        if (encoded == null || encoded.length < 16) return null;
        try (var input = new javax.imageio.stream.MemoryCacheImageInputStream(new ByteArrayInputStream(encoded))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0), side = Math.min(width, height);
                if (side < 1 || Math.max(width, height) > 12_000) return null;
                var options = reader.getDefaultReadParam();
                int step = Math.max(1, side / (LARGE * 2));
                options.setSourceSubsampling(step, step, 0, 0);
                var image = reader.read(0, options);
                side = Math.min(image.getWidth(), image.getHeight());
                var square = image.getSubimage((image.getWidth() - side) / 2, (image.getHeight() - side) / 2, side, side);
                int[] large = scale(square, LARGE), small = scale(square, SMALL);
                return new Pixels(large, small, tint(small), width / (float)height);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException broken) {
            return null;
        }
    }

    private static int[] scale(BufferedImage source, int size) {
        var from = source;
        // Halving steps keep small pictures smooth instead of sparkling.
        for (int side = source.getWidth(); side / 2 >= size;) from = draw(from, side /= 2);
        var last = draw(from, size);
        return last.getRGB(0, 0, size, size, null, 0, size);
    }

    private static BufferedImage draw(BufferedImage source, int size) {
        var target = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        var pen = target.createGraphics();
        pen.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        pen.drawImage(source, 0, 0, size, size, null);
        pen.dispose();
        return target;
    }

    /** The colour people would name first, light enough to glow on a dark panel. */
    private static int tint(int[] pixels) {
        double[] sum = new double[4];
        for (int pixel : pixels) {
            float[] hsb = Color.RGBtoHSB(pixel >> 16 & 255, pixel >> 8 & 255, pixel & 255, null);
            double weight = .001 + hsb[1] * hsb[1] * hsb[2];
            for (int i = 0; i < 3; i++) sum[i] += weight * (pixel >> 16 - 8 * i & 255);
            sum[3] += weight;
        }
        float[] hsb = Color.RGBtoHSB((int)(sum[0] / sum[3]), (int)(sum[1] / sum[3]), (int)(sum[2] / sum[3]), null);
        return 0xff000000 | Color.HSBtoRGB(hsb[0], Math.min(.6f, hsb[1]), Math.max(.8f, hsb[2]));
    }

    @Override public void close() {
        worker.shutdownNow();
        measurer.shutdownNow();
    }
}
